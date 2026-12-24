package dev.openhusky.core.schedule;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence SPI for durable scheduled wakeups (RFC-019 §4.3).
 *
 * <p>Built-in {@link InMemoryScheduleStore} ships in {@code openhusky-core}; multi-pod durable
 * JDBC persistence ({@code FOR UPDATE SKIP LOCKED}) lives in {@code openhusky-cluster-jdbc}.</p>
 */
public interface ScheduleStore {

    /**
     * Convenience overload persisting a schedule with unlimited quotas.
     */
    default ScheduleRecord create(ScheduleRecord record) {
        return create(record, ScheduleQuotas.unlimited());
    }

    /**
     * Atomically enforces {@code quotas} and active-only {@code (sessionId, dedupKey)} idempotency
     * before persisting {@code record}. If an {@link ScheduleStatus#ACTIVE} record with the same
     * {@code (sessionId, dedupKey)} already exists, returns that existing record idempotently.
     */
    ScheduleRecord create(ScheduleRecord record, ScheduleQuotas quotas);

    Optional<ScheduleRecord> get(String scheduleId);

    List<ScheduleRecord> listBySession(String sessionId, boolean activeOnly);

    int countActiveBySession(String sessionId);

    int countActiveByTenant(String tenantId);

    /**
     * Cancels an active schedule owned by {@code sessionId}. Returns {@code true} if transitioned
     * from {@link ScheduleStatus#ACTIVE} to {@link ScheduleStatus#CANCELLED}.
     */
    boolean cancel(String scheduleId, String sessionId, Instant now);

    /**
     * Cancels all {@link ScheduleStatus#ACTIVE} schedules owned by {@code sessionId} (for example,
     * when the owning session is explicitly deleted).
     *
     * @return number of schedules cancelled
     */
    int cancelAllBySession(String sessionId, Instant now);

    /**
     * Cancels only {@link ScheduleStatus#ACTIVE} schedules owned by {@code sessionId} where
     * {@link ScheduleRecord#discardOnAbort()} is {@code true}, preserving durable future reminders.
     *
     * @return number of schedules cancelled
     */
    int cancelAbortableBySession(String sessionId, Instant now);

    /**
     * Cancels all {@link ScheduleStatus#ACTIVE} schedules for {@code sessionId} whose
     * {@link TimerCondition} matches an incoming notification:
     * <ul>
     *   <li>{@link TimerCondition#TYPE_ON_ANY_INJECT}; or</li>
     *   <li>{@link TimerCondition#TYPE_ON_TASK_COMPLETED} when {@code completedTaskId} is non-null
     *       and equals {@code cancelConditionTarget}.</li>
     * </ul>
     *
     * @return number of schedules cancelled
     */
    int cancelMatchingCondition(String sessionId, String completedTaskId, Instant now);

    /**
     * Atomically claims up to {@code limit} due {@link ScheduleStatus#ACTIVE} schedules
     * ({@code nextRunAt <= now} and unclaimed or {@code claimExpiresAt <= now}) for
     * {@code ownerInstanceId} with lease duration {@code claimLease}.
     *
     * <p>When {@code nowOverride} is {@code null}, implementations default to their authoritative
     * clock (e.g., {@code clock.instant()} in memory or database {@code CURRENT_TIMESTAMP} in JDBC).</p>
     */
    List<ScheduleRecord> claimDue(Instant nowOverride, String ownerInstanceId, Duration claimLease, int limit);

    /**
     * Completes a claimed fire execution, releasing the claim and updating status/nextRunAt/fireCount.
     */
    boolean completeFire(String scheduleId,
                         String ownerInstanceId,
                         ScheduleStatus nextStatus,
                         Instant lastRunAt,
                         Instant nextRunAt,
                         int newFireCount,
                         Instant updatedAt);

    /**
     * Records a delivery failure (or permanent cancellation/DLQ) for a claimed schedule,
     * releasing the claim and storing {@code lastError}.
     */
    boolean recordFailure(String scheduleId,
                          String ownerInstanceId,
                          ScheduleStatus nextStatus,
                          int consecutiveFailures,
                          Instant nextRunAt,
                          String lastError,
                          Instant updatedAt);

    /**
     * Releases an active claim without modifying schedule status or fire count (used during
     * graceful shutdown so another pod can claim immediately without waiting for lease expiry).
     */
    boolean unclaim(String scheduleId, String ownerInstanceId, Instant updatedAt);

    /**
     * Returns the earliest {@code nextRunAt} among all {@link ScheduleStatus#ACTIVE} schedules.
     */
    Optional<Instant> nextDueAt();

    /**
     * 一次查询返回权威当前时间与最近可领取时间（综合 {@code next_run_at} 与未过期 {@code claim_expires_at}）。
     *
     * <p>第三方或旧实现可保持默认返回 {@link Optional#empty()}，调度器将回退至原有有界检查，
     * 避免因本机时钟偏差无限推迟领取。</p>
     */
    default Optional<ClaimWindow> nextClaimableWindow() {
        return Optional.empty();
    }

    /**
     * 返回存储自带的可选跨节点变更通知通道（如 PG LISTEN/NOTIFY 或 Redis Pub/Sub）。
     */
    default Optional<ScheduleWakeupChannel> wakeupChannel() {
        return Optional.empty();
    }

    /**
     * 权威时钟与最近可领取时间快照；{@code nextClaimableAt} 为 {@code null} 表示无 ACTIVE 任务。
     */
    record ClaimWindow(Instant now, Instant nextClaimableAt) {
        public ClaimWindow {
            if (now == null) {
                throw new IllegalArgumentException("ClaimWindow.now must not be null");
            }
        }
    }

    /**
     * Returns the current consecutive autonomous wakeup count for {@code sessionId} since the
     * last genuine human user turn.
     */
    int getAutonomousWakeupCount(String sessionId);

    /**
     * Atomically checks and increments the autonomous wakeup counter for {@code sessionId}.
     *
     * <p>When {@code maxAllowed > 0} and the current count is already {@code >= maxAllowed},
     * returns {@code false} without incrementing. Otherwise increments atomically by {@code 1}
     * and returns {@code true}.</p>
     */
    boolean tryIncrementAutonomousWakeup(String sessionId, int maxAllowed, Instant now);

    /** Return the original firing time if this claimed occurrence has already reserved quota. */
    Optional<Instant> reservedDurableWakeup(ScheduleRecord claimed);

    /**
     * Atomically reserve one quota unit for the claimed schedule and fire count. Retries return the
     * original occurrence time without charging again. Empty means the session limit was reached.
     */
    Optional<Instant> reserveDurableWakeup(ScheduleRecord claimed, int maxAllowed, Instant now);

    /**
     * Decrements the autonomous wakeup counter for {@code sessionId} (floored at {@code 0}),
     * refunding a previously reserved slot when wakeup delivery fails, is skipped, or is
     * deduplicated as an already-delivered command.
     */
    void decrementAutonomousWakeup(String sessionId, Instant now);

    /**
     * Resets the autonomous wakeup counter for {@code sessionId} to {@code 0} across all pods
     * (invoked on genuine human user turns or session cancellation).
     */
    void resetAutonomousWakeupCount(String sessionId, Instant now);
}
