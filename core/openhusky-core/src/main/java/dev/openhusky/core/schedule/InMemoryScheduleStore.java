package dev.openhusky.core.schedule;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Zero-dependency, virtual-thread-safe in-memory {@link ScheduleStore} (RFC-019 §4.3).
 *
 * <p>Enforces active-only {@code (sessionId, dedupKey)} idempotency and atomic
 * {@link ScheduleQuotas} under a single {@link ReentrantLock}.</p>
 */
public final class InMemoryScheduleStore implements ScheduleStore {

    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, ScheduleRecord> records = new LinkedHashMap<>();
    private final Map<String, String> dedupIndex = new LinkedHashMap<>();
    private final Map<String, Instant> reservedOccurrences = new LinkedHashMap<>();
    private final Map<String, Integer> autonomousWakeupCounts = new LinkedHashMap<>();

    public InMemoryScheduleStore() {
        this(Clock.systemUTC());
    }

    public InMemoryScheduleStore(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    @Override
    public ScheduleRecord create(ScheduleRecord record, ScheduleQuotas quotas) {
        Objects.requireNonNull(record, "record");
        ScheduleQuotas effectiveQuotas = quotas != null ? quotas : ScheduleQuotas.unlimited();
        lock.lock();
        try {
            String dedupComposite = (record.dedupKey() != null && !record.dedupKey().isBlank())
                    ? dedupCompositeKey(record.sessionId(), record.dedupKey())
                    : null;
            if (dedupComposite != null) {
                String existingId = dedupIndex.get(dedupComposite);
                if (existingId != null) {
                    ScheduleRecord existing = records.get(existingId);
                    if (existing != null && existing.status() == ScheduleStatus.ACTIVE) {
                        return existing;
                    }
                    dedupIndex.remove(dedupComposite);
                }
            }
            if (records.containsKey(record.scheduleId())) {
                throw new IllegalStateException("Schedule already exists: " + record.scheduleId());
            }
            if (record.status() == ScheduleStatus.ACTIVE) {
                int sessionActive = countActiveBySessionLocked(record.sessionId());
                if (sessionActive >= effectiveQuotas.maxActivePerSession()) {
                    throw new IllegalStateException(
                            "Maximum active schedules per session (" + effectiveQuotas.maxActivePerSession()
                                    + ") reached for session '" + record.sessionId() + "'");
                }
                if (record.tenantId() != null && !record.tenantId().isBlank()) {
                    int tenantActive = countActiveByTenantLocked(record.tenantId());
                    if (tenantActive >= effectiveQuotas.maxActivePerTenant()) {
                        throw new IllegalStateException(
                                "Maximum active schedules per tenant (" + effectiveQuotas.maxActivePerTenant()
                                        + ") reached for tenant '" + record.tenantId() + "'");
                    }
                }
            }
            records.put(record.scheduleId(), record);
            if (dedupComposite != null && record.status() == ScheduleStatus.ACTIVE) {
                dedupIndex.put(dedupComposite, record.scheduleId());
            }
            return record;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<ScheduleRecord> get(String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            return Optional.empty();
        }
        lock.lock();
        try {
            return Optional.ofNullable(records.get(scheduleId));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<ScheduleRecord> listBySession(String sessionId, boolean activeOnly) {
        if (sessionId == null || sessionId.isBlank()) {
            return List.of();
        }
        lock.lock();
        try {
            List<ScheduleRecord> result = new ArrayList<>();
            for (ScheduleRecord record : records.values()) {
                if (!sessionId.equals(record.sessionId())) {
                    continue;
                }
                if (activeOnly && record.status() != ScheduleStatus.ACTIVE) {
                    continue;
                }
                result.add(record);
            }
            result.sort(Comparator.comparing(ScheduleRecord::createdAt));
            return result.isEmpty() ? List.of() : List.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int countActiveBySession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            return countActiveBySessionLocked(sessionId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int countActiveByTenant(String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            return countActiveByTenantLocked(tenantId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean cancel(String scheduleId, String sessionId, Instant now) {
        if (scheduleId == null || scheduleId.isBlank() || sessionId == null || sessionId.isBlank()) {
            return false;
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        lock.lock();
        try {
            ScheduleRecord current = records.get(scheduleId);
            if (current == null || !sessionId.equals(current.sessionId()) || current.status() != ScheduleStatus.ACTIVE) {
                return false;
            }
            ScheduleRecord updated = transitionToCancelled(current, effectiveNow);
            records.put(scheduleId, updated);
            evictDedupIfTerminal(updated);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int cancelAllBySession(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        lock.lock();
        try {
            int cancelled = 0;
            for (Map.Entry<String, ScheduleRecord> entry : records.entrySet()) {
                ScheduleRecord current = entry.getValue();
                if (!sessionId.equals(current.sessionId()) || current.status() != ScheduleStatus.ACTIVE) {
                    continue;
                }
                ScheduleRecord updated = transitionToCancelled(current, effectiveNow);
                entry.setValue(updated);
                evictDedupIfTerminal(updated);
                cancelled++;
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int cancelAbortableBySession(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        lock.lock();
        try {
            int cancelled = 0;
            for (Map.Entry<String, ScheduleRecord> entry : records.entrySet()) {
                ScheduleRecord current = entry.getValue();
                if (!sessionId.equals(current.sessionId())
                        || current.status() != ScheduleStatus.ACTIVE
                        || !current.discardOnAbort()) {
                    continue;
                }
                ScheduleRecord updated = transitionToCancelled(current, effectiveNow);
                entry.setValue(updated);
                evictDedupIfTerminal(updated);
                cancelled++;
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int cancelMatchingCondition(String sessionId, String completedTaskId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        Instant effectiveNow = now != null ? now : clock.instant();
        lock.lock();
        try {
            int cancelled = 0;
            for (Map.Entry<String, ScheduleRecord> entry : records.entrySet()) {
                ScheduleRecord current = entry.getValue();
                if (!sessionId.equals(current.sessionId()) || current.status() != ScheduleStatus.ACTIVE) {
                    continue;
                }
                boolean matches = TimerCondition.TYPE_ON_ANY_INJECT.equalsIgnoreCase(current.cancelConditionType())
                        || (completedTaskId != null
                        && !completedTaskId.isBlank()
                        && TimerCondition.TYPE_ON_TASK_COMPLETED.equalsIgnoreCase(current.cancelConditionType())
                        && completedTaskId.equals(current.cancelConditionTarget()));
                if (!matches) {
                    continue;
                }
                ScheduleRecord updated = transitionToCancelled(current, effectiveNow);
                entry.setValue(updated);
                evictDedupIfTerminal(updated);
                cancelled++;
            }
            return cancelled;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<ScheduleRecord> claimDue(Instant nowOverride, String ownerInstanceId, Duration claimLease, int limit) {
        Objects.requireNonNull(ownerInstanceId, "ownerInstanceId");
        Objects.requireNonNull(claimLease, "claimLease");
        if (limit <= 0) {
            return List.of();
        }
        Instant now = nowOverride != null ? nowOverride : clock.instant();
        Instant claimUntil = now.plus(claimLease);
        lock.lock();
        try {
            List<ScheduleRecord> candidates = new ArrayList<>();
            for (ScheduleRecord record : records.values()) {
                if (record.status() != ScheduleStatus.ACTIVE || record.nextRunAt() == null) {
                    continue;
                }
                if (record.nextRunAt().isAfter(now)) {
                    continue;
                }
                if (record.claimExpiresAt() != null && record.claimExpiresAt().isAfter(now)) {
                    continue;
                }
                candidates.add(record);
            }
            if (candidates.isEmpty()) {
                return List.of();
            }
            candidates.sort(Comparator.comparing(ScheduleRecord::nextRunAt));
            int count = Math.min(limit, candidates.size());
            List<ScheduleRecord> claimed = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                ScheduleRecord current = candidates.get(i);
                ScheduleRecord leased = new ScheduleRecord(
                        current.scheduleId(),
                        current.sessionId(),
                        current.tenantId(),
                        current.principalId(),
                        current.kind(),
                        current.cronExpression(),
                        current.intervalSeconds(),
                        current.timezone(),
                        current.prompt(),
                        current.deliveryMode(),
                        current.overlapPolicy(),
                        current.quietOnNoAction(),
                        current.discardOnAbort(),
                        current.cancelConditionType(),
                        current.cancelConditionTarget(),
                        current.status(),
                        current.nextRunAt(),
                        current.lastRunAt(),
                        current.fireCount(),
                        current.maxFires(),
                        current.expiresAt(),
                        current.jitterMaxMs(),
                        current.consecutiveFailures(),
                        current.maxFailures(),
                        current.lastError(),
                        ownerInstanceId,
                        claimUntil,
                        current.dedupKey(),
                        current.metadata(),
                        current.createdAt(),
                        now
                );
                records.put(current.scheduleId(), leased);
                claimed.add(leased);
            }
            return List.copyOf(claimed);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean completeFire(String scheduleId,
                                String ownerInstanceId,
                                ScheduleStatus nextStatus,
                                Instant lastRunAt,
                                Instant nextRunAt,
                                int newFireCount,
                                Instant updatedAt) {
        Objects.requireNonNull(scheduleId, "scheduleId");
        Objects.requireNonNull(ownerInstanceId, "ownerInstanceId");
        Objects.requireNonNull(nextStatus, "nextStatus");
        Instant effectiveNow = updatedAt != null ? updatedAt : clock.instant();
        lock.lock();
        try {
            ScheduleRecord current = records.get(scheduleId);
            if (current == null
                    || current.status() != ScheduleStatus.ACTIVE
                    || !ownerInstanceId.equals(current.claimedBy())) {
                return false;
            }
            ScheduleRecord updated = new ScheduleRecord(
                    current.scheduleId(),
                    current.sessionId(),
                    current.tenantId(),
                    current.principalId(),
                    current.kind(),
                    current.cronExpression(),
                    current.intervalSeconds(),
                    current.timezone(),
                    current.prompt(),
                    current.deliveryMode(),
                    current.overlapPolicy(),
                    current.quietOnNoAction(),
                    current.discardOnAbort(),
                    current.cancelConditionType(),
                    current.cancelConditionTarget(),
                    nextStatus,
                    nextStatus == ScheduleStatus.ACTIVE ? nextRunAt : null,
                    lastRunAt,
                    newFireCount,
                    current.maxFires(),
                    current.expiresAt(),
                    current.jitterMaxMs(),
                    0,
                    current.maxFailures(),
                    null,
                    null,
                    null,
                    current.dedupKey(),
                    current.metadata(),
                    current.createdAt(),
                    effectiveNow
            );
            records.put(scheduleId, updated);
            reservedOccurrences.remove(scheduleId);
            evictDedupIfTerminal(updated);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean recordFailure(String scheduleId,
                                 String ownerInstanceId,
                                 ScheduleStatus nextStatus,
                                 int consecutiveFailures,
                                 Instant nextRunAt,
                                 String lastError,
                                 Instant updatedAt) {
        Objects.requireNonNull(scheduleId, "scheduleId");
        Objects.requireNonNull(ownerInstanceId, "ownerInstanceId");
        Objects.requireNonNull(nextStatus, "nextStatus");
        Instant effectiveNow = updatedAt != null ? updatedAt : clock.instant();
        lock.lock();
        try {
            ScheduleRecord current = records.get(scheduleId);
            if (current == null
                    || current.status() != ScheduleStatus.ACTIVE
                    || !ownerInstanceId.equals(current.claimedBy())) {
                return false;
            }
            ScheduleRecord updated = new ScheduleRecord(
                    current.scheduleId(),
                    current.sessionId(),
                    current.tenantId(),
                    current.principalId(),
                    current.kind(),
                    current.cronExpression(),
                    current.intervalSeconds(),
                    current.timezone(),
                    current.prompt(),
                    current.deliveryMode(),
                    current.overlapPolicy(),
                    current.quietOnNoAction(),
                    current.discardOnAbort(),
                    current.cancelConditionType(),
                    current.cancelConditionTarget(),
                    nextStatus,
                    nextStatus == ScheduleStatus.ACTIVE ? nextRunAt : null,
                    current.lastRunAt(),
                    current.fireCount(),
                    current.maxFires(),
                    current.expiresAt(),
                    current.jitterMaxMs(),
                    consecutiveFailures,
                    current.maxFailures(),
                    lastError,
                    null,
                    null,
                    current.dedupKey(),
                    current.metadata(),
                    current.createdAt(),
                    effectiveNow
            );
            records.put(scheduleId, updated);
            evictDedupIfTerminal(updated);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean unclaim(String scheduleId, String ownerInstanceId, Instant updatedAt) {
        if (scheduleId == null || scheduleId.isBlank() || ownerInstanceId == null || ownerInstanceId.isBlank()) {
            return false;
        }
        Instant effectiveNow = updatedAt != null ? updatedAt : clock.instant();
        lock.lock();
        try {
            ScheduleRecord current = records.get(scheduleId);
            if (current == null
                    || current.status() != ScheduleStatus.ACTIVE
                    || !ownerInstanceId.equals(current.claimedBy())) {
                return false;
            }
            ScheduleRecord updated = new ScheduleRecord(
                    current.scheduleId(),
                    current.sessionId(),
                    current.tenantId(),
                    current.principalId(),
                    current.kind(),
                    current.cronExpression(),
                    current.intervalSeconds(),
                    current.timezone(),
                    current.prompt(),
                    current.deliveryMode(),
                    current.overlapPolicy(),
                    current.quietOnNoAction(),
                    current.discardOnAbort(),
                    current.cancelConditionType(),
                    current.cancelConditionTarget(),
                    current.status(),
                    current.nextRunAt(),
                    current.lastRunAt(),
                    current.fireCount(),
                    current.maxFires(),
                    current.expiresAt(),
                    current.jitterMaxMs(),
                    current.consecutiveFailures(),
                    current.maxFailures(),
                    current.lastError(),
                    null,
                    null,
                    current.dedupKey(),
                    current.metadata(),
                    current.createdAt(),
                    effectiveNow
            );
            records.put(scheduleId, updated);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Instant> nextDueAt() {
        lock.lock();
        try {
            Instant earliest = null;
            for (ScheduleRecord record : records.values()) {
                if (record.status() == ScheduleStatus.ACTIVE && record.nextRunAt() != null) {
                    if (earliest == null || record.nextRunAt().isBefore(earliest)) {
                        earliest = record.nextRunAt();
                    }
                }
            }
            return Optional.ofNullable(earliest);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<ClaimWindow> nextClaimableWindow() {
        lock.lock();
        try {
            Instant now = clock.instant();
            Instant earliest = null;
            for (ScheduleRecord record : records.values()) {
                if (record.status() != ScheduleStatus.ACTIVE || record.nextRunAt() == null) {
                    continue;
                }
                Instant claimableAt = record.nextRunAt();
                if (record.claimExpiresAt() != null && record.claimExpiresAt().isAfter(claimableAt)) {
                    claimableAt = record.claimExpiresAt();
                }
                if (earliest == null || claimableAt.isBefore(earliest)) {
                    earliest = claimableAt;
                }
            }
            return Optional.of(new ClaimWindow(now, earliest));
        } finally {
            lock.unlock();
        }
    }

    @Override
    public int getAutonomousWakeupCount(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        lock.lock();
        try {
            return autonomousWakeupCounts.getOrDefault(sessionId, 0);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Instant> reservedDurableWakeup(ScheduleRecord claimed) {
        return durableWakeup(claimed, false, 0, null);
    }

    @Override
    public Optional<Instant> reserveDurableWakeup(ScheduleRecord claimed, int maxAllowed, Instant now) {
        return durableWakeup(claimed, true, maxAllowed, now);
    }

    private Optional<Instant> durableWakeup(ScheduleRecord claimed, boolean reserve, int maxAllowed, Instant now) {
        lock.lock();
        try {
            ScheduleRecord current = records.get(claimed.scheduleId());
            if (current == null || current.fireCount() != claimed.fireCount() || current.claimedBy() == null
                    || !current.claimedBy().equals(claimed.claimedBy())) {
                throw new IllegalStateException("Schedule claim no longer owns this occurrence");
            }
            Instant reserved = reservedOccurrences.get(current.scheduleId());
            if (!reserve || reserved != null) return Optional.ofNullable(reserved);
            if (!tryIncrementAutonomousWakeup(current.sessionId(), maxAllowed, now)) return Optional.empty();
            reservedOccurrences.put(current.scheduleId(), current.nextRunAt());
            return Optional.of(current.nextRunAt());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean tryIncrementAutonomousWakeup(String sessionId, int maxAllowed, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        lock.lock();
        try {
            int current = autonomousWakeupCounts.getOrDefault(sessionId, 0);
            if (maxAllowed > 0 && current >= maxAllowed) {
                return false;
            }
            autonomousWakeupCounts.put(sessionId, current + 1);
            return true;
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void decrementAutonomousWakeup(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        lock.lock();
        try {
            int current = autonomousWakeupCounts.getOrDefault(sessionId, 0);
            if (current <= 1) {
                autonomousWakeupCounts.remove(sessionId);
            } else {
                autonomousWakeupCounts.put(sessionId, current - 1);
            }
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void resetAutonomousWakeupCount(String sessionId, Instant now) {
        if (sessionId == null || sessionId.isBlank()) {
            return;
        }
        lock.lock();
        try {
            autonomousWakeupCounts.remove(sessionId);
        } finally {
            lock.unlock();
        }
    }

    private int countActiveBySessionLocked(String sessionId) {
        int count = 0;
        for (ScheduleRecord record : records.values()) {
            if (record.status() == ScheduleStatus.ACTIVE && sessionId.equals(record.sessionId())) {
                count++;
            }
        }
        return count;
    }

    private int countActiveByTenantLocked(String tenantId) {
        int count = 0;
        for (ScheduleRecord record : records.values()) {
            if (record.status() == ScheduleStatus.ACTIVE && tenantId.equals(record.tenantId())) {
                count++;
            }
        }
        return count;
    }

    private static ScheduleRecord transitionToCancelled(ScheduleRecord current, Instant effectiveNow) {
        return new ScheduleRecord(
                current.scheduleId(),
                current.sessionId(),
                current.tenantId(),
                current.principalId(),
                current.kind(),
                current.cronExpression(),
                current.intervalSeconds(),
                current.timezone(),
                current.prompt(),
                current.deliveryMode(),
                current.overlapPolicy(),
                current.quietOnNoAction(),
                current.discardOnAbort(),
                current.cancelConditionType(),
                current.cancelConditionTarget(),
                ScheduleStatus.CANCELLED,
                null,
                current.lastRunAt(),
                current.fireCount(),
                current.maxFires(),
                current.expiresAt(),
                current.jitterMaxMs(),
                current.consecutiveFailures(),
                current.maxFailures(),
                current.lastError(),
                null,
                null,
                current.dedupKey(),
                current.metadata(),
                current.createdAt(),
                effectiveNow
        );
    }

    private void evictDedupIfTerminal(ScheduleRecord record) {
        if (record.status().isTerminal()) reservedOccurrences.remove(record.scheduleId());
        if (record.status().isTerminal() && record.dedupKey() != null && !record.dedupKey().isBlank()) {
            String key = dedupCompositeKey(record.sessionId(), record.dedupKey());
            dedupIndex.remove(key, record.scheduleId());
        }
    }

    private static String dedupCompositeKey(String sessionId, String dedupKey) {
        return sessionId + "\u0000" + dedupKey;
    }
}
