package dev.openhusky.core.schedule;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.DurableSessionConflictException;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.SessionQuarantinedException;
import dev.openhusky.core.durable.TurnRecord;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.event.EventContext;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunTerminationReason;
import dev.openhusky.core.runtime.SessionAccessDeniedException;
import dev.openhusky.core.runtime.WakeupOutcome;
import dev.openhusky.core.subagent.BackgroundTaskRecord;
import dev.openhusky.core.subagent.BackgroundTaskStore;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionHead;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

/**
 * Durable scheduled wakeup dispatcher (RFC-019).
 *
 * <p>Polls a {@link ScheduleStore} for due schedules, atomically claims them under a lease,
 * enforces anti-runaway guardrails (minimum interval floor across one-shot/interval/cron,
 * hard {@code maxFires}, hard {@code expiresAt} TTL, atomic session/tenant {@link ScheduleQuotas},
 * session-level autonomous wakeup cap reset only on genuine human turns, missed-tick coalescing,
 * bounded random jitter, and {@link OverlapPolicy}), delivers idempotent {@code <scheduled-wakeup>}
 * notifications through {@link AgentRuntime#deliverInjectAsync}, and closes the async failure
 * feedback loop (deleted-session cancellation, immediate permanent-failure DLQ, exponential backoff
 * on transient failures).</p>
 */
public final class ScheduleDispatcher implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ScheduleDispatcher.class);

    public static final String SOURCE_SCHEDULE = "SCHEDULE";
    public static final int DEFAULT_MAX_AUTONOMOUS_WAKEUPS = 50;
    public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(200);
    public static final Duration DEFAULT_MAX_POLL_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_NOTIFIED_MAX_POLL_INTERVAL = Duration.ofSeconds(60);
    private static final long MAX_BACKOFF_SECONDS = 300L; // 5 minutes
    private static final Pattern CLOSING_WAKEUP_TAG =
            Pattern.compile("</scheduled-wakeup>", Pattern.CASE_INSENSITIVE);

    private final AgentRuntime runtime;
    private final DurableTurnRuntime durableTurnRuntime;
    private final ScheduleStore scheduleStore;
    private final BackgroundTaskStore backgroundTaskStore;
    private final ScheduleQuotas quotas;
    private final Duration pollInterval;
    private final Duration maxPollInterval;
    private final boolean scheduleNotifyEnabled;
    private final ScheduleWakeupChannel wakeupChannel;
    private final Duration notifiedMaxPollInterval;
    private final Duration claimLease;
    private final Duration minInterval;
    private final Duration defaultTtl;
    private final Duration maxFutureHorizon;
    private final int defaultMaxFires;
    private final long defaultJitterMaxMs;
    private final int maxFailures;
    private final int maxAutonomousWakeupsWithoutHumanInput;
    private final int batchLimit;
    private final Clock clock;
    private final boolean explicitClock;
    private final BiConsumer<ScheduleRecord, WakeupOutcome> outcomeListener;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final ReentrantLock pollerLock = new ReentrantLock();
    private final Condition pollerWakeup = pollerLock.newCondition();
    private volatile boolean wakeupPending = false;
    private volatile boolean initialCatchUpCompleted = false;
    private volatile boolean lastWindowQuerySupported = false;
    private volatile Thread pollerThread;
    private volatile AutoCloseable wakeupSubscription;
    private volatile AutoCloseable healthSubscription;
    private final AutoCloseable injectSubscription;
    private final AutoCloseable humanTurnSubscription;
    private final AutoCloseable runtimeEventSubscription;

    private ScheduleDispatcher(Builder builder) {
        this.runtime = Objects.requireNonNull(builder.runtime, "runtime");
        this.durableTurnRuntime = builder.durableTurnRuntime;
        this.clock = builder.clock != null ? builder.clock : Clock.systemUTC();
        this.explicitClock = builder.explicitClock;
        this.scheduleStore = builder.scheduleStore != null
                ? builder.scheduleStore
                : new InMemoryScheduleStore(this.clock);
        this.backgroundTaskStore = builder.backgroundTaskStore;
        this.quotas = builder.quotas != null ? builder.quotas : ScheduleQuotas.defaults();
        this.pollInterval = builder.pollInterval != null ? builder.pollInterval : DEFAULT_POLL_INTERVAL;
        this.maxPollInterval = resolveMaxPollInterval(
                this.pollInterval, builder.maxPollInterval, builder.pollIntervalExplicit);
        this.scheduleNotifyEnabled = builder.scheduleNotifyEnabled;
        this.wakeupChannel = resolveWakeupChannel(
                this.scheduleNotifyEnabled, builder.wakeupChannel, this.scheduleStore);
        this.notifiedMaxPollInterval = resolveNotifiedMaxPollInterval(
                this.scheduleNotifyEnabled, this.maxPollInterval, builder.notifiedMaxPollInterval);
        this.claimLease = builder.claimLease != null ? builder.claimLease : Duration.ofSeconds(30);
        this.minInterval = builder.minInterval != null ? builder.minInterval : Duration.ofSeconds(10);
        this.defaultTtl = builder.defaultTtl != null ? builder.defaultTtl : Duration.ofDays(7);
        this.maxFutureHorizon = builder.maxFutureHorizon != null ? builder.maxFutureHorizon : this.defaultTtl;
        this.defaultMaxFires = builder.defaultMaxFires;
        this.defaultJitterMaxMs = builder.defaultJitterMaxMs;
        this.maxFailures = builder.maxFailures;
        this.maxAutonomousWakeupsWithoutHumanInput = builder.maxAutonomousWakeupsWithoutHumanInput;
        this.batchLimit = builder.batchLimit;
        this.outcomeListener = builder.outcomeListener;

        // Early-cancel ON_ANY_INJECT / ON_TASK_COMPLETED timers whenever non-schedule injects arrive
        this.injectSubscription = registerConditionCancelHook(runtime, scheduleStore, clock, closed);
        // Reset shared autonomous wakeup counter ONLY when a genuine human user turn executes
        this.humanTurnSubscription = registerHumanTurnResetHook(runtime, scheduleStore, clock, closed);
        // On single-turn run abort, cancel ONLY discardOnAbort == true schedules (never unrelated reminders)
        this.runtimeEventSubscription = runtime.addEventListener(this::onRuntimeEvent);

        if (builder.autoStart) {
            start();
        }
    }

    private static Duration resolveMaxPollInterval(
            Duration pollInterval, Duration explicitMax, boolean pollIntervalExplicit) {
        if (explicitMax != null) {
            if (explicitMax.compareTo(pollInterval) < 0) {
                throw new IllegalArgumentException(
                        "maxPollInterval (" + explicitMax + ") must be >= pollInterval (" + pollInterval + ")");
            }
            return explicitMax;
        }
        if (pollIntervalExplicit && pollInterval.compareTo(Duration.ofMillis(100)) < 0) {
            return pollInterval;
        }
        return pollInterval.compareTo(DEFAULT_MAX_POLL_INTERVAL) > 0 ? pollInterval : DEFAULT_MAX_POLL_INTERVAL;
    }

    private static ScheduleWakeupChannel resolveWakeupChannel(
            boolean notifyEnabled, ScheduleWakeupChannel explicitChannel, ScheduleStore store) {
        if (!notifyEnabled) {
            return ScheduleWakeupChannel.noop();
        }
        if (explicitChannel != null) {
            return explicitChannel;
        }
        return store.wakeupChannel().orElseGet(ScheduleWakeupChannel::noop);
    }

    private static Duration resolveNotifiedMaxPollInterval(
            boolean notifyEnabled, Duration maxPollInterval, Duration explicitNotifiedMax) {
        if (explicitNotifiedMax != null) {
            if (notifyEnabled && explicitNotifiedMax.compareTo(maxPollInterval) < 0) {
                throw new IllegalArgumentException(
                        "notifiedMaxPollInterval (" + explicitNotifiedMax
                                + ") must be >= maxPollInterval (" + maxPollInterval + ")");
            }
            return explicitNotifiedMax;
        }
        return maxPollInterval.compareTo(DEFAULT_NOTIFIED_MAX_POLL_INTERVAL) > 0
                ? maxPollInterval
                : DEFAULT_NOTIFIED_MAX_POLL_INTERVAL;
    }

    public static Builder builder(AgentRuntime runtime) {
        return new Builder(runtime);
    }

    /**
     * Registers lightweight multi-pod schedule hooks on {@code runtime} without requiring a polling
     * {@link ScheduleDispatcher} on API/worker pods (RFC-019 §4.2):
     * <ul>
     *   <li>Early-cancels {@link TimerCondition} timers when non-schedule injects arrive; and</li>
     *   <li>Resets the shared autonomous wakeup counter in {@code scheduleStore} on genuine human turns.</li>
     * </ul>
     */
    public static AutoCloseable registerConditionCancelHook(AgentRuntime runtime,
                                                            ScheduleStore scheduleStore,
                                                            Clock clock) {
        Objects.requireNonNull(runtime, "runtime");
        Objects.requireNonNull(scheduleStore, "scheduleStore");
        Clock effectiveClock = clock != null ? clock : Clock.systemUTC();
        AtomicBoolean closedFlag = new AtomicBoolean(false);
        AutoCloseable injectSub = registerConditionCancelHook(runtime, scheduleStore, effectiveClock, closedFlag);
        AutoCloseable humanTurnSub = registerHumanTurnResetHook(runtime, scheduleStore, effectiveClock, closedFlag);
        return () -> {
            closedFlag.set(true);
            closeQuietly(injectSub);
            closeQuietly(humanTurnSub);
        };
    }

    private static AutoCloseable registerHumanTurnResetHook(AgentRuntime runtime,
                                                            ScheduleStore scheduleStore,
                                                            Clock clock,
                                                            AtomicBoolean closedFlag) {
        return runtime.addHumanTurnListener(sessionId -> {
            if (closedFlag.get() || sessionId == null || sessionId.isBlank()) {
                return;
            }
            try {
                scheduleStore.resetAutonomousWakeupCount(sessionId, clock.instant());
            } catch (RuntimeException ex) {
                LOG.warn("Failed to reset autonomous wakeup counter for session '{}': {}",
                        sessionId, ex.getMessage(), ex);
            }
        });
    }

    private static AutoCloseable registerConditionCancelHook(AgentRuntime runtime,
                                                             ScheduleStore scheduleStore,
                                                             Clock clock,
                                                             AtomicBoolean closedFlag) {
        return runtime.addInjectListener(inject -> {
            if (closedFlag.get() || inject == null || SOURCE_SCHEDULE.equalsIgnoreCase(inject.source())) {
                return;
            }
            String taskId = null;
            Object taskObj = inject.metadata().get("taskId");
            if (taskObj instanceof String s && !s.isBlank()) {
                taskId = s;
            }
            try {
                scheduleStore.cancelMatchingCondition(inject.sessionId(), taskId, clock.instant());
            } catch (RuntimeException ex) {
                LOG.warn("Failed to evaluate TimerCondition early cancellation for session '{}': {}",
                        inject.sessionId(), ex.getMessage(), ex);
            }
        });
    }

    public ScheduleStore scheduleStore() {
        return scheduleStore;
    }

    public DurableTurnRuntime durableTurnRuntime() {
        return durableTurnRuntime;
    }

    public Clock clock() {
        return clock;
    }

    public Duration minInterval() {
        return minInterval;
    }

    public Duration defaultTtl() {
        return defaultTtl;
    }

    public Duration maxFutureHorizon() {
        return maxFutureHorizon;
    }

    public ScheduleQuotas quotas() {
        return quotas;
    }

    public int defaultMaxFires() {
        return defaultMaxFires;
    }

    public int maxAutonomousWakeupsWithoutHumanInput() {
        return maxAutonomousWakeupsWithoutHumanInput;
    }

    public int autonomousWakeupCount(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        return scheduleStore.getAutonomousWakeupCount(sessionId);
    }

    public void resetAutonomousWakeupCount(String sessionId) {
        if (sessionId != null && !sessionId.isBlank()) {
            scheduleStore.resetAutonomousWakeupCount(sessionId, clock.instant());
        }
    }

    public Duration pollInterval() {
        return pollInterval;
    }

    public Duration maxPollInterval() {
        return maxPollInterval;
    }

    public boolean scheduleNotifyEnabled() {
        return scheduleNotifyEnabled;
    }

    public ScheduleWakeupChannel wakeupChannel() {
        return wakeupChannel;
    }

    public Duration notifiedMaxPollInterval() {
        return notifiedMaxPollInterval;
    }

    public Duration effectiveMaxPollInterval() {
        return (scheduleNotifyEnabled
                && initialCatchUpCompleted
                && lastWindowQuerySupported
                && wakeupChannel.isHealthy())
                ? notifiedMaxPollInterval
                : maxPollInterval;
    }

    public void start() {
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        // 启动时先注册监听，再进入读计划与等待循环，避免漏掉初始化窗口内的变更通知。
        if (scheduleNotifyEnabled && wakeupChannel != ScheduleWakeupChannel.noop()) {
            try {
                this.healthSubscription = wakeupChannel.onHealthChange(this::onWakeupHealthChange);
                this.wakeupSubscription = wakeupChannel.subscribeScheduleChanged(this::signalPoller);
            } catch (RuntimeException ex) {
                LOG.debug("Failed to subscribe schedule wakeup channel (falling back to bounded checks): {}",
                        ex.getMessage());
                closeQuietly(healthSubscription);
                healthSubscription = null;
            }
        }
        this.pollerThread = HuskyExecutors.startThread(
                "openhusky-schedule-poller-" + runtime.instanceId(),
                this::pollLoop
        );
    }

    public ScheduleRecord scheduleOnceDelay(String sessionId,
                                            Principal principal,
                                            Duration delay,
                                            String prompt,
                                            TimerCondition condition,
                                            ScheduleDeliveryMode deliveryMode,
                                            String dedupKey,
                                            Map<String, Object> metadata) {
        return scheduleOnceDelay(sessionId, principal, delay, prompt, condition, deliveryMode,
                OverlapPolicy.INJECT_AT_STEP, false, dedupKey, metadata);
    }

    public ScheduleRecord scheduleOnceDelay(String sessionId,
                                            Principal principal,
                                            Duration delay,
                                            String prompt,
                                            TimerCondition condition,
                                            ScheduleDeliveryMode deliveryMode,
                                            OverlapPolicy overlapPolicy,
                                            boolean discardOnAbort,
                                            String dedupKey,
                                            Map<String, Object> metadata) {
        ensureOpen();
        Objects.requireNonNull(delay, "delay");
        if (delay.isNegative()) {
            throw new IllegalArgumentException("delay must not be negative: " + delay);
        }
        Instant now = clock.instant();
        Instant runAt = now.plus(delay);
        return createOneShot(sessionId, principal, ScheduleKind.ONCE_DELAY, runAt, prompt,
                condition, deliveryMode, overlapPolicy, discardOnAbort, dedupKey, metadata, now);
    }

    public ScheduleRecord scheduleOnceAt(String sessionId,
                                         Principal principal,
                                         Instant runAt,
                                         String prompt,
                                         TimerCondition condition,
                                         ScheduleDeliveryMode deliveryMode,
                                         String dedupKey,
                                         Map<String, Object> metadata) {
        return scheduleOnceAt(sessionId, principal, runAt, prompt, condition, deliveryMode,
                OverlapPolicy.INJECT_AT_STEP, false, dedupKey, metadata);
    }

    public ScheduleRecord scheduleOnceAt(String sessionId,
                                         Principal principal,
                                         Instant runAt,
                                         String prompt,
                                         TimerCondition condition,
                                         ScheduleDeliveryMode deliveryMode,
                                         OverlapPolicy overlapPolicy,
                                         boolean discardOnAbort,
                                         String dedupKey,
                                         Map<String, Object> metadata) {
        ensureOpen();
        Objects.requireNonNull(runAt, "runAt");
        Instant now = clock.instant();
        return createOneShot(sessionId, principal, ScheduleKind.ONCE_AT, runAt, prompt,
                condition, deliveryMode, overlapPolicy, discardOnAbort, dedupKey, metadata, now);
    }

    public ScheduleRecord scheduleInterval(String sessionId,
                                           Principal principal,
                                           Duration interval,
                                           String prompt,
                                           Integer maxFires,
                                           Duration ttl,
                                           Long jitterMaxMs,
                                           ScheduleDeliveryMode deliveryMode,
                                           String dedupKey,
                                           Map<String, Object> metadata) {
        return scheduleInterval(sessionId, principal, interval, prompt, maxFires, ttl, jitterMaxMs,
                deliveryMode, OverlapPolicy.SKIP_IF_BUSY, false, false, dedupKey, metadata);
    }

    public ScheduleRecord scheduleInterval(String sessionId,
                                           Principal principal,
                                           Duration interval,
                                           String prompt,
                                           Integer maxFires,
                                           Duration ttl,
                                           Long jitterMaxMs,
                                           ScheduleDeliveryMode deliveryMode,
                                           OverlapPolicy overlapPolicy,
                                           boolean quietOnNoAction,
                                           boolean discardOnAbort,
                                           String dedupKey,
                                           Map<String, Object> metadata) {
        ensureOpen();
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(interval, "interval");
        requireNonBlankPrompt(prompt);
        ensureAutonomousBudget(sessionId);
        if (interval.compareTo(minInterval) < 0) {
            throw new IllegalArgumentException(
                    "Interval " + interval.toSeconds() + "s is below minimum allowed floor of "
                            + minInterval.toSeconds() + "s");
        }
        Principal effectivePrincipal = effectivePrincipal(principal);
        Instant now = clock.instant();
        int effectiveMaxFires = resolveMaxFires(maxFires);
        Duration effectiveTtl = resolveTtl(ttl);
        long effectiveJitter = resolveJitterMs(jitterMaxMs);
        Instant expiresAt = now.plus(effectiveTtl);
        Instant nextRunAt = now.plus(interval).plusMillis(computeJitterMs(effectiveJitter));

        ScheduleRecord record = new ScheduleRecord(
                "sched-" + UUID.randomUUID().toString().substring(0, 12),
                sessionId,
                effectivePrincipal.tenantId(),
                effectivePrincipal.id(),
                ScheduleKind.INTERVAL,
                null,
                interval.toSeconds(),
                "UTC",
                prompt,
                deliveryMode != null ? deliveryMode : ScheduleDeliveryMode.WAKEUP,
                overlapPolicy != null ? overlapPolicy : OverlapPolicy.SKIP_IF_BUSY,
                quietOnNoAction,
                discardOnAbort,
                TimerCondition.TYPE_NONE,
                null,
                ScheduleStatus.ACTIVE,
                nextRunAt,
                null,
                0,
                effectiveMaxFires,
                expiresAt,
                effectiveJitter,
                0,
                maxFailures,
                null,
                null,
                null,
                normalizeDedupKey(dedupKey),
                metadata,
                now,
                now
        );
        ScheduleRecord stored = scheduleStore.create(record, quotas);
        emitUpdated(stored, effectivePrincipal, now);
        if (stored.status() == ScheduleStatus.ACTIVE) {
            signalPoller();
        }
        return stored;
    }

    public ScheduleRecord scheduleCron(String sessionId,
                                       Principal principal,
                                       String cronExpression,
                                       ZoneId zoneId,
                                       String prompt,
                                       Integer maxFires,
                                       Duration ttl,
                                       Long jitterMaxMs,
                                       ScheduleDeliveryMode deliveryMode,
                                       String dedupKey,
                                       Map<String, Object> metadata) {
        return scheduleCron(sessionId, principal, cronExpression, zoneId, prompt, maxFires, ttl, jitterMaxMs,
                deliveryMode, OverlapPolicy.SKIP_IF_BUSY, false, false, dedupKey, metadata);
    }

    public ScheduleRecord scheduleCron(String sessionId,
                                       Principal principal,
                                       String cronExpression,
                                       ZoneId zoneId,
                                       String prompt,
                                       Integer maxFires,
                                       Duration ttl,
                                       Long jitterMaxMs,
                                       ScheduleDeliveryMode deliveryMode,
                                       OverlapPolicy overlapPolicy,
                                       boolean quietOnNoAction,
                                       boolean discardOnAbort,
                                       String dedupKey,
                                       Map<String, Object> metadata) {
        ensureOpen();
        Objects.requireNonNull(sessionId, "sessionId");
        requireNonBlankPrompt(prompt);
        ensureAutonomousBudget(sessionId);
        CronExpression parsed = CronExpression.parse(cronExpression);
        ZoneId effectiveZone = zoneId != null ? zoneId : ZoneId.of("UTC");
        Instant now = clock.instant();
        Optional<ZonedDateTime> firstOpt = parsed.nextAfter(now.atZone(effectiveZone));
        if (firstOpt.isEmpty()) {
            throw new IllegalArgumentException("Cron expression has no upcoming firing time: '" + cronExpression + "'");
        }
        ZonedDateTime t1 = firstOpt.get();
        validateCronMinInterval(parsed, t1, cronExpression);

        Principal effectivePrincipal = effectivePrincipal(principal);
        int effectiveMaxFires = resolveMaxFires(maxFires);
        Duration effectiveTtl = resolveTtl(ttl);
        long effectiveJitter = resolveJitterMs(jitterMaxMs);
        Instant expiresAt = now.plus(effectiveTtl);
        Instant nextRunAt = t1.toInstant().plusMillis(computeJitterMs(effectiveJitter));
        if (!nextRunAt.isBefore(expiresAt)) {
            throw new IllegalArgumentException(
                    "First cron firing time (" + nextRunAt + ") is at or after expiresAt (" + expiresAt + ")");
        }

        ScheduleRecord record = new ScheduleRecord(
                "sched-" + UUID.randomUUID().toString().substring(0, 12),
                sessionId,
                effectivePrincipal.tenantId(),
                effectivePrincipal.id(),
                ScheduleKind.CRON,
                parsed.expression(),
                null,
                effectiveZone.getId(),
                prompt,
                deliveryMode != null ? deliveryMode : ScheduleDeliveryMode.WAKEUP,
                overlapPolicy != null ? overlapPolicy : OverlapPolicy.SKIP_IF_BUSY,
                quietOnNoAction,
                discardOnAbort,
                TimerCondition.TYPE_NONE,
                null,
                ScheduleStatus.ACTIVE,
                nextRunAt,
                null,
                0,
                effectiveMaxFires,
                expiresAt,
                effectiveJitter,
                0,
                maxFailures,
                null,
                null,
                null,
                normalizeDedupKey(dedupKey),
                metadata,
                now,
                now
        );
        ScheduleRecord stored = scheduleStore.create(record, quotas);
        emitUpdated(stored, effectivePrincipal, now);
        if (stored.status() == ScheduleStatus.ACTIVE) {
            signalPoller();
        }
        return stored;
    }

    public boolean cancelSchedule(String sessionId, Principal principal, String scheduleId) {
        Objects.requireNonNull(sessionId, "sessionId");
        if (scheduleId == null || scheduleId.isBlank()) {
            return false;
        }
        Principal effectivePrincipal = effectivePrincipal(principal);
        Optional<ScheduleRecord> existing = scheduleStore.get(scheduleId);
        if (existing.isEmpty() || !isAuthorized(existing.get(), sessionId, effectivePrincipal)) {
            return false;
        }
        Instant now = clock.instant();
        boolean cancelled = scheduleStore.cancel(scheduleId, sessionId, now);
        if (cancelled) {
            ScheduleRecord r = existing.get();
            runtime.emitRuntimeEvent(sessionId, effectivePrincipal, new AgentEvent.ScheduleUpdated(
                    sessionId, scheduleId, r.kind().name(), ScheduleStatus.CANCELLED.name(), null, now));
        }
        return cancelled;
    }

    /**
     * Cancels all active schedules owned by {@code sessionId} (intended for explicit session deletion).
     */
    public int cancelAllForSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return 0;
        }
        Instant now = clock.instant();
        scheduleStore.resetAutonomousWakeupCount(sessionId, now);
        return scheduleStore.cancelAllBySession(sessionId, now);
    }

    public List<ScheduleRecord> listSchedules(String sessionId, Principal principal, boolean activeOnly) {
        Objects.requireNonNull(sessionId, "sessionId");
        Principal effectivePrincipal = effectivePrincipal(principal);
        List<ScheduleRecord> raw = scheduleStore.listBySession(sessionId, activeOnly);
        if (raw.isEmpty()) {
            return List.of();
        }
        List<ScheduleRecord> visible = new ArrayList<>(raw.size());
        for (ScheduleRecord record : raw) {
            if (isAuthorized(record, sessionId, effectivePrincipal)) {
                visible.add(record);
            }
        }
        return visible.isEmpty() ? List.of() : List.copyOf(visible);
    }

    /**
     * Claims due schedules and dispatches each onto {@code runtime.toolExecutor()}.
     *
     * @return number of due schedules claimed
     */
    public int pollOnce() {
        if (closed.get() || runtime.isShuttingDown()) {
            return 0;
        }
        Instant nowOverride = explicitClock ? clock.instant() : null;
        List<ScheduleRecord> claimed = scheduleStore.claimDue(nowOverride, runtime.instanceId(), claimLease, batchLimit);
        for (ScheduleRecord record : claimed) {
            if (closed.get() || runtime.isShuttingDown()) {
                safeUnclaim(record);
                continue;
            }
            try {
                runtime.toolExecutor().execute(() -> fireClaimed(record));
            } catch (RuntimeException ex) {
                if (closed.get() || runtime.isShuttingDown()) {
                    safeUnclaim(record);
                } else {
                    LOG.warn("Failed to submit claimed schedule '{}' for session '{}': {}",
                            record.scheduleId(), record.sessionId(), ex.getMessage(), ex);
                    recordDeliveryFailure(record, false, errorMessageOf(ex), clock.instant());
                }
            }
        }
        return claimed.size();
    }

    /**
     * Claims due schedules, executes their delivery handlers, and waits for all dispatched
     * fire handlers (including asynchronous idle-wakeup completion and store updates) in this
     * tick to finish. Ideal for deterministic tests.
     */
    public int pollOnceAndAwait() {
        if (closed.get() || runtime.isShuttingDown()) {
            return 0;
        }
        Instant nowOverride = explicitClock ? clock.instant() : null;
        List<ScheduleRecord> claimed = scheduleStore.claimDue(nowOverride, runtime.instanceId(), claimLease, batchLimit);
        if (claimed.isEmpty()) {
            return 0;
        }
        List<CompletableFuture<Void>> futures = new ArrayList<>(claimed.size());
        for (ScheduleRecord record : claimed) {
            if (closed.get() || runtime.isShuttingDown()) {
                safeUnclaim(record);
                continue;
            }
            CompletableFuture<Void> done = new CompletableFuture<>();
            futures.add(done);
            try {
                runtime.toolExecutor().execute(() -> {
                    try {
                        fireClaimed(record).whenComplete((ignored, err) -> {
                            if (err != null) {
                                done.completeExceptionally(err);
                            } else {
                                done.complete(null);
                            }
                        });
                    } catch (Throwable t) {
                        done.completeExceptionally(t);
                    }
                });
            } catch (RuntimeException ex) {
                if (closed.get() || runtime.isShuttingDown()) {
                    safeUnclaim(record);
                } else {
                    recordDeliveryFailure(record, false, errorMessageOf(ex), clock.instant());
                }
                done.complete(null);
            }
        }
        for (CompletableFuture<Void> f : futures) {
            f.join();
        }
        return claimed.size();
    }

    private void pollLoop() {
        while (!closed.get() && !runtime.isShuttingDown() && !Thread.currentThread().isInterrupted()) {
            clearWakeupPending();
            boolean healthy = isWakeupSubscriptionHealthy();
            if (!healthy) {
                initialCatchUpCompleted = false;
            }
            WaitDecision decision = evaluateWaitDecision(healthy);
            if (closed.get() || runtime.isShuttingDown()) {
                break;
            }
            if (!decision.sleepDuration.isZero()) {
                boolean timedOut = awaitNextPoll(decision.sleepDuration);
                if (!timedOut || !decision.claimOnTimeout) {
                    continue;
                }
            }
            try {
                if (pollOnce() == 0) {
                    awaitNextPoll(pollInterval);
                }
            } catch (RuntimeException ex) {
                LOG.error("ScheduleDispatcher failed to claim due schedules", ex);
                awaitNextPoll(pollInterval);
            }
        }
    }

    private boolean isWakeupSubscriptionHealthy() {
        return scheduleNotifyEnabled && wakeupSubscription != null && wakeupChannel.isHealthy();
    }

    private void onWakeupHealthChange() {
        if (closed.get()) {
            return;
        }
        if (!wakeupChannel.isHealthy()) {
            initialCatchUpCompleted = false;
        }
        signalPoller();
    }

    private WaitDecision evaluateWaitDecision(boolean healthy) {
        try {
            Optional<ScheduleStore.ClaimWindow> windowOpt = scheduleStore.nextClaimableWindow();
            if (windowOpt.isPresent()) {
                lastWindowQuerySupported = true;
                if (healthy) {
                    initialCatchUpCompleted = true;
                }
                Duration cap = (healthy && isWakeupSubscriptionHealthy())
                        ? notifiedMaxPollInterval
                        : maxPollInterval;
                ScheduleStore.ClaimWindow window = windowOpt.get();
                if (window.nextClaimableAt() == null) {
                    return WaitDecision.sleep(cap);
                }
                Instant now = explicitClock ? clock.instant() : window.now();
                Duration delay = Duration.between(now, window.nextClaimableAt());
                if (delay.isZero() || delay.isNegative()) {
                    return WaitDecision.claimNow();
                }
                return WaitDecision.sleep(delay.compareTo(cap) < 0 ? delay : cap);
            }
            lastWindowQuerySupported = false;
            initialCatchUpCompleted = false;
            Optional<Instant> nextDue = scheduleStore.nextDueAt();
            if (nextDue.isEmpty()) {
                return WaitDecision.sleep(maxPollInterval);
            }
            Duration delay = Duration.between(clock.instant(), nextDue.get());
            if (delay.isZero() || delay.isNegative()) {
                return WaitDecision.claimNow();
            }
            // 旧存储没有权威时钟快照，定期交给存储判断到期，避免本机慢钟推迟领取。
            return new WaitDecision(true, delay.compareTo(maxPollInterval) < 0 ? delay : maxPollInterval);
        } catch (RuntimeException ex) {
            LOG.error("Failed to evaluate ScheduleDispatcher wait plan", ex);
            return WaitDecision.sleep(pollInterval);
        }
    }

    private void clearWakeupPending() {
        pollerLock.lock();
        try {
            wakeupPending = false;
        } finally {
            pollerLock.unlock();
        }
    }

    private boolean awaitNextPoll(Duration sleepDuration) {
        long remaining = Math.max(TimeUnit.MILLISECONDS.toNanos(1), sleepDuration.toNanos());
        pollerLock.lock();
        try {
            while (!closed.get() && !runtime.isShuttingDown() && !wakeupPending) {
                if (remaining <= 0) {
                    return true;
                }
                remaining = pollerWakeup.awaitNanos(remaining);
            }
            return false;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            pollerLock.unlock();
        }
    }

    private void signalPoller() {
        pollerLock.lock();
        try {
            wakeupPending = true;
            pollerWakeup.signalAll();
        } finally {
            pollerLock.unlock();
        }
    }

    private record WaitDecision(boolean claimOnTimeout, Duration sleepDuration) {
        private static final WaitDecision CLAIM_NOW = new WaitDecision(true, Duration.ZERO);

        static WaitDecision claimNow() {
            return CLAIM_NOW;
        }

        static WaitDecision sleep(Duration duration) {
            return new WaitDecision(false, duration);
        }
    }

    private CompletableFuture<Void> fireClaimed(ScheduleRecord record) {
        if (closed.get() || runtime.isShuttingDown()) {
            safeUnclaim(record);
            return CompletableFuture.completedFuture(null);
        }
        Instant now = clock.instant();
        Principal principal = reconstructPrincipal(record);

        if (record.expiresAt() != null && !now.isBefore(record.expiresAt())) {
            scheduleStore.completeFire(
                    record.scheduleId(), runtime.instanceId(), ScheduleStatus.EXPIRED,
                    record.lastRunAt(), null, record.fireCount(), now);
            runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                    record.sessionId(), record.scheduleId(), record.kind().name(),
                    ScheduleStatus.EXPIRED.name(), null, now));
            return CompletableFuture.completedFuture(null);
        }

        if (runtime.sessionStore().getHeader(record.sessionId()).isEmpty()) {
            scheduleStore.recordFailure(
                    record.scheduleId(), runtime.instanceId(), ScheduleStatus.CANCELLED,
                    record.consecutiveFailures(), null, "Target session deleted or not found", now);
            runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                    record.sessionId(), record.scheduleId(), record.kind().name(),
                    ScheduleStatus.CANCELLED.name(), null, now));
            return CompletableFuture.completedFuture(null);
        }

        boolean durableWakeup = durableTurnRuntime != null && record.deliveryMode() == ScheduleDeliveryMode.WAKEUP;
        boolean skipIfBusy = record.overlapPolicy() == OverlapPolicy.SKIP_IF_BUSY;
        // 已提交的回合本身也会使会话繁忙，重试必须先恢复原触发时间。
        Instant reserved = durableWakeup && skipIfBusy ? scheduleStore.reservedDurableWakeup(record).orElse(null) : null;
        if (reserved == null && skipIfBusy && isSessionBusyOrSuspended(record.sessionId())) {
            NextScheduleState next = computeNextState(record, record.fireCount(), now);
            scheduleStore.completeFire(
                    record.scheduleId(),
                    runtime.instanceId(),
                    next.status,
                    record.lastRunAt(),
                    next.nextRunAt,
                    record.fireCount(),
                    now
            );
            runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                    record.sessionId(), record.scheduleId(), record.kind().name(),
                    next.status.name(), next.nextRunAt, now));
            return CompletableFuture.completedFuture(null);
        }

        Instant occurrenceFireTime = record.nextRunAt();
        boolean admitted;
        if (durableWakeup) {
            occurrenceFireTime = reserved != null ? reserved
                    : scheduleStore.reserveDurableWakeup(record, maxAutonomousWakeupsWithoutHumanInput, now)
                    .orElse(null);
            admitted = occurrenceFireTime != null;
        } else {
            admitted = scheduleStore.tryIncrementAutonomousWakeup(record.sessionId(), maxAutonomousWakeupsWithoutHumanInput, now);
        }
        if (!admitted) {
            String capError = "Autonomous wakeup limit (" + maxAutonomousWakeupsWithoutHumanInput
                    + ") reached without human input";
            scheduleStore.recordFailure(
                    record.scheduleId(), runtime.instanceId(), ScheduleStatus.CANCELLED,
                    record.consecutiveFailures(), null, capError, now);
            runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                    record.sessionId(), record.scheduleId(), record.kind().name(),
                    ScheduleStatus.CANCELLED.name(), null, now));
            return CompletableFuture.completedFuture(null);
        }

        int newFireCount = record.fireCount() + 1;
        String deterministicCommandId = "sched:" + record.scheduleId() + ":" + newFireCount
                + ":a" + record.consecutiveFailures();
        try {
            String wakeupText = formatWakeupMessage(record, newFireCount, occurrenceFireTime);
            Map<String, Object> injectMeta = new LinkedHashMap<>();
            injectMeta.put("scheduleId", record.scheduleId());
            injectMeta.put("scheduleKind", record.kind().name());
            injectMeta.put("fireCount", newFireCount);
            if (record.quietOnNoAction()) {
                injectMeta.put("quietOnNoAction", Boolean.TRUE);
            }
            if (!record.metadata().isEmpty()) {
                for (Map.Entry<String, Object> entry : record.metadata().entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        injectMeta.putIfAbsent(entry.getKey(), entry.getValue());
                    }
                }
            }
            boolean wakeOnIdle = record.deliveryMode() == ScheduleDeliveryMode.WAKEUP;
            if (durableWakeup) {
                return fireAsDurableTurn(record, principal, newFireCount, now, wakeupText, injectMeta);
            }
            RunControlPlane.Command.Inject inject = new RunControlPlane.Command.Inject(
                    deterministicCommandId,
                    record.sessionId(),
                    wakeupText,
                    SOURCE_SCHEDULE,
                    injectMeta,
                    record.discardOnAbort(),
                    principal.id(),
                    now
            );
            CompletableFuture<WakeupOutcome> deliveryFuture =
                    runtime.deliverInjectAsync(record.sessionId(), principal, inject, wakeOnIdle);
            return deliveryFuture.handle((outcome, throwable) -> {
                if (throwable != null) {
                    Throwable cause = (throwable instanceof CompletionException ce && ce.getCause() != null)
                            ? ce.getCause()
                            : throwable;
                    LOG.warn("Failed to deliver scheduled wakeup '{}' for session '{}': {}",
                            record.scheduleId(), record.sessionId(), cause.getMessage(), cause);
                    Instant failedAt = clock.instant();
                    safeDecrementAutonomousWakeup(record.sessionId(), failedAt);
                    recordDeliveryFailure(record, false, errorMessageOf(cause), failedAt);
                    return null;
                }
                handleWakeupOutcome(record, principal, newFireCount, now, outcome);
                return null;
            });
        } catch (RuntimeException ex) {
            LOG.warn("Failed to deliver scheduled wakeup '{}' for session '{}': {}",
                    record.scheduleId(), record.sessionId(), ex.getMessage(), ex);
            safeDecrementAutonomousWakeup(record.sessionId(), now);
            recordDeliveryFailure(record, false, errorMessageOf(ex), now);
            return CompletableFuture.completedFuture(null);
        }
    }

    private CompletableFuture<Void> fireAsDurableTurn(ScheduleRecord record,
                                                      Principal principal,
                                                      int newFireCount,
                                                      Instant fireTime,
                                                      String wakeupText,
                                                      Map<String, Object> injectMeta) {
        String idempotencyKey = "sched:" + record.scheduleId() + ":" + newFireCount;
        TurnSubmission submission = TurnSubmission.builder(record.sessionId(), wakeupText)
                .idempotencyKey(idempotencyKey)
                .source(SOURCE_SCHEDULE)
                .metadata(injectMeta)
                .build();
        try {
            durableTurnRuntime.submit(principal, submission);
        } catch (SessionQuarantinedException | SessionAccessDeniedException perm) {
            handleWakeupOutcome(record, principal, newFireCount, fireTime,
                    WakeupOutcome.failedPermanent(errorMessageOf(perm)));
            return CompletableFuture.completedFuture(null);
        } catch (DurableSessionConflictException conflict) {
            handleWakeupOutcome(record, principal, newFireCount, fireTime,
                    WakeupOutcome.failedTransient(errorMessageOf(conflict)));
            return CompletableFuture.completedFuture(null);
        } catch (RuntimeException ex) {
            handleWakeupOutcome(record, principal, newFireCount, fireTime,
                    WakeupOutcome.failedTransient(errorMessageOf(ex)));
            return CompletableFuture.completedFuture(null);
        }
        // 提交已成功，回写失败时让租约过期，重试沿用同一触发时间和配额。
        try {
            handleWakeupOutcome(record, principal, newFireCount, fireTime, WakeupOutcome.wokenAndCompleted(false));
        } catch (RuntimeException completeEx) {
            LOG.error("Failed to complete admitted schedule " + record.scheduleId()
                    + " for session " + record.sessionId() + ", retrying after claim expiry", completeEx);
        }
        return CompletableFuture.completedFuture(null);
    }

    private void handleWakeupOutcome(ScheduleRecord record,
                                     Principal principal,
                                     int newFireCount,
                                     Instant fireTime,
                                     WakeupOutcome outcome) {
        WakeupOutcome effective = outcome != null ? outcome : WakeupOutcome.failedTransient("Null wakeup outcome");
        Instant completedAt = clock.instant();
        if (outcomeListener != null) {
            try {
                outcomeListener.accept(record, effective);
            } catch (RuntimeException ex) {
                LOG.warn("Schedule outcome listener threw exception for schedule '{}': {}",
                        record.scheduleId(), ex.getMessage(), ex);
            }
        }

        WakeupOutcome.Status status = effective.status();
        if (status == WakeupOutcome.Status.SKIPPED_SESSION_DELETED) {
            safeDecrementAutonomousWakeup(record.sessionId(), completedAt);
            scheduleStore.recordFailure(
                    record.scheduleId(), runtime.instanceId(), ScheduleStatus.CANCELLED,
                    record.consecutiveFailures(), null,
                    effective.errorMessage() != null ? effective.errorMessage() : "Target session deleted",
                    completedAt);
            runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                    record.sessionId(), record.scheduleId(), record.kind().name(),
                    ScheduleStatus.CANCELLED.name(), null, completedAt));
            return;
        }
        if (status == WakeupOutcome.Status.FAILED_PERMANENT || effective.permanentlyFailed()) {
            safeDecrementAutonomousWakeup(record.sessionId(), completedAt);
            recordDeliveryFailure(record, true, effective.errorMessage(), completedAt);
            return;
        }
        if (status == WakeupOutcome.Status.FAILED_TRANSIENT) {
            if (durableTurnRuntime == null || record.deliveryMode() != ScheduleDeliveryMode.WAKEUP
                    || record.consecutiveFailures() + 1 >= record.maxFailures()) {
                safeDecrementAutonomousWakeup(record.sessionId(), completedAt);
            }
            recordDeliveryFailure(record, false, effective.errorMessage(), completedAt);
            return;
        }

        if (status == WakeupOutcome.Status.DUPLICATE_IGNORED) {
            safeDecrementAutonomousWakeup(record.sessionId(), completedAt);
        }
        NextScheduleState next = computeNextState(record, newFireCount, fireTime);
        scheduleStore.completeFire(
                record.scheduleId(),
                runtime.instanceId(),
                next.status,
                fireTime,
                next.nextRunAt,
                newFireCount,
                completedAt
        );
        if (next.status == ScheduleStatus.ACTIVE) {
            signalPoller();
        }
        runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                record.sessionId(), record.scheduleId(), record.kind().name(),
                next.status.name(), next.nextRunAt, completedAt));
    }

    private void recordDeliveryFailure(ScheduleRecord record, boolean permanent, String errorMessage, Instant now) {
        int failures = record.consecutiveFailures() + 1;
        Principal principal = reconstructPrincipal(record);
        String errMsg = (errorMessage != null && !errorMessage.isBlank()) ? errorMessage : "Delivery failed";
        if (permanent || failures >= record.maxFailures()) {
            scheduleStore.recordFailure(
                    record.scheduleId(), runtime.instanceId(), ScheduleStatus.DEAD_LETTER,
                    failures, null, errMsg, now);
            runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                    record.sessionId(), record.scheduleId(), record.kind().name(),
                    ScheduleStatus.DEAD_LETTER.name(), null, now));
            return;
        }
        long backoffSec = computeBackoffSeconds(failures);
        Instant retryAt = now.plusSeconds(backoffSec);
        scheduleStore.recordFailure(
                record.scheduleId(), runtime.instanceId(), ScheduleStatus.ACTIVE,
                failures, retryAt, errMsg, now);
        signalPoller();
        runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                record.sessionId(), record.scheduleId(), record.kind().name(),
                ScheduleStatus.ACTIVE.name(), retryAt, now));
    }

    private boolean isSessionBusyOrSuspended(String sessionId) {
        if (runtime.leaseManager().isLeased(sessionId)) {
            return true;
        }
        if (durableTurnRuntime != null && durableTurnRuntime.turnStore().hasActiveTurn(sessionId)) {
            return true;
        }
        Optional<SessionHead> headOpt = runtime.sessionStore().loadHead(sessionId);
        return headOpt.isPresent() && headOpt.get().snapshot().activePendingApproval().isPresent();
    }

    private void onRuntimeEvent(EventContext context, AgentEvent event) {
        if (closed.get()) {
            return;
        }
        if (event instanceof AgentEvent.RunFinished rf
                && rf.terminationReason() == RunTerminationReason.ABORTED) {
            try {
                scheduleStore.cancelAbortableBySession(rf.sessionId(), clock.instant());
            } catch (RuntimeException ex) {
                LOG.warn("Failed to cancel abortable schedules on run abort for session '{}': {}",
                        rf.sessionId(), ex.getMessage(), ex);
            }
        }
    }

    private void safeUnclaim(ScheduleRecord record) {
        try {
            scheduleStore.unclaim(record.scheduleId(), runtime.instanceId(), clock.instant());
        } catch (RuntimeException ex) {
            LOG.warn("Failed to unclaim schedule '{}' during shutdown: {}",
                    record.scheduleId(), ex.getMessage(), ex);
        }
    }

    private void safeDecrementAutonomousWakeup(String sessionId, Instant now) {
        try {
            scheduleStore.decrementAutonomousWakeup(sessionId, now);
        } catch (RuntimeException ex) {
            LOG.warn("Failed to refund autonomous wakeup slot for session '{}': {}",
                    sessionId, ex.getMessage(), ex);
        }
    }

    private void validateCronMinInterval(CronExpression parsed, ZonedDateTime t1, String rawExpression) {
        Optional<ZonedDateTime> t2Opt = parsed.nextAfter(t1);
        if (t2Opt.isEmpty()) {
            return;
        }
        ZonedDateTime t2 = t2Opt.get();
        Duration gap12 = Duration.between(t1.toInstant(), t2.toInstant());
        if (gap12.compareTo(minInterval) < 0) {
            throw new IllegalArgumentException(
                    "Cron expression '" + rawExpression + "' fires every " + gap12.toSeconds()
                            + "s, which is below minimum allowed floor of " + minInterval.toSeconds() + "s");
        }
        Optional<ZonedDateTime> t3Opt = parsed.nextAfter(t2);
        if (t3Opt.isPresent()) {
            Duration gap23 = Duration.between(t2.toInstant(), t3Opt.get().toInstant());
            if (gap23.compareTo(minInterval) < 0) {
                throw new IllegalArgumentException(
                        "Cron expression '" + rawExpression + "' fires every " + gap23.toSeconds()
                                + "s, which is below minimum allowed floor of " + minInterval.toSeconds() + "s");
            }
        }
    }

    private void ensureAutonomousBudget(String sessionId) {
        int current = autonomousWakeupCount(sessionId);
        if (current >= maxAutonomousWakeupsWithoutHumanInput) {
            throw new IllegalStateException(
                    "Autonomous wakeup cap (" + maxAutonomousWakeupsWithoutHumanInput
                            + ") reached for session '" + sessionId
                            + "' without human input; wait for a user turn before scheduling again");
        }
    }

    private NextScheduleState computeNextState(ScheduleRecord record, int newFireCount, Instant now) {
        if (record.kind() == ScheduleKind.ONCE_DELAY || record.kind() == ScheduleKind.ONCE_AT) {
            return new NextScheduleState(ScheduleStatus.COMPLETED, null);
        }
        if (record.maxFires() > 0 && newFireCount >= record.maxFires()) {
            return new NextScheduleState(ScheduleStatus.COMPLETED, null);
        }
        Instant nextRunAt;
        if (record.kind() == ScheduleKind.INTERVAL) {
            long intervalSec = record.intervalSeconds() != null
                    ? Math.max(minInterval.toSeconds(), record.intervalSeconds())
                    : minInterval.toSeconds();
            // Missed-tick coalescing: always advance strictly past 'now' (+ bounded random jitter)
            nextRunAt = now.plusSeconds(intervalSec).plusMillis(computeJitterMs(record.jitterMaxMs()));
        } else {
            CronExpression cron = CronExpression.parse(record.cronExpression());
            ZoneId zone = ZoneId.of(record.timezone());
            // Missed-tick coalescing: strictly next firing instant after 'now'
            Optional<ZonedDateTime> nextOpt = cron.nextAfter(now.atZone(zone));
            if (nextOpt.isEmpty()) {
                return new NextScheduleState(ScheduleStatus.COMPLETED, null);
            }
            nextRunAt = nextOpt.get().toInstant().plusMillis(computeJitterMs(record.jitterMaxMs()));
        }
        if (record.expiresAt() != null && !nextRunAt.isBefore(record.expiresAt())) {
            return new NextScheduleState(ScheduleStatus.EXPIRED, null);
        }
        return new NextScheduleState(ScheduleStatus.ACTIVE, nextRunAt);
    }

    private ScheduleRecord createOneShot(String sessionId,
                                         Principal principal,
                                         ScheduleKind kind,
                                         Instant runAt,
                                         String prompt,
                                         TimerCondition condition,
                                         ScheduleDeliveryMode deliveryMode,
                                         OverlapPolicy overlapPolicy,
                                         boolean discardOnAbort,
                                         String dedupKey,
                                         Map<String, Object> metadata,
                                         Instant now) {
        Objects.requireNonNull(sessionId, "sessionId");
        requireNonBlankPrompt(prompt);
        ensureAutonomousBudget(sessionId);
        Principal effectivePrincipal = effectivePrincipal(principal);
        TimerCondition effectiveCondition = condition != null ? condition : TimerCondition.none();

        // Creation-time race check: if conditioned on a background task that is already terminal,
        // return an already-cancelled record immediately instead of persisting a stale timer.
        if (effectiveCondition instanceof TimerCondition.OnTaskCompleted onTask && backgroundTaskStore != null) {
            Optional<BackgroundTaskRecord> taskOpt = backgroundTaskStore.get(onTask.taskId());
            if (taskOpt.isPresent() && taskOpt.get().status().isTerminal()) {
                return new ScheduleRecord(
                        "sched-" + UUID.randomUUID().toString().substring(0, 12),
                        sessionId,
                        effectivePrincipal.tenantId(),
                        effectivePrincipal.id(),
                        kind,
                        null,
                        null,
                        "UTC",
                        prompt,
                        deliveryMode != null ? deliveryMode : ScheduleDeliveryMode.WAKEUP,
                        overlapPolicy != null ? overlapPolicy : OverlapPolicy.INJECT_AT_STEP,
                        false,
                        discardOnAbort,
                        effectiveCondition.type(),
                        effectiveCondition.target(),
                        ScheduleStatus.CANCELLED,
                        null,
                        null,
                        0,
                        1,
                        null,
                        0L,
                        0,
                        maxFailures,
                        "Condition task already terminal: " + onTask.taskId(),
                        null,
                        null,
                        normalizeDedupKey(dedupKey),
                        metadata,
                        now,
                        now
                );
            }
        }

        ScheduleRecord record = new ScheduleRecord(
                "sched-" + UUID.randomUUID().toString().substring(0, 12),
                sessionId,
                effectivePrincipal.tenantId(),
                effectivePrincipal.id(),
                kind,
                null,
                null,
                "UTC",
                prompt,
                deliveryMode != null ? deliveryMode : ScheduleDeliveryMode.WAKEUP,
                overlapPolicy != null ? overlapPolicy : OverlapPolicy.INJECT_AT_STEP,
                false,
                discardOnAbort,
                effectiveCondition.type(),
                effectiveCondition.target(),
                ScheduleStatus.ACTIVE,
                runAt,
                null,
                0,
                1,
                null,
                0L,
                0,
                maxFailures,
                null,
                null,
                null,
                normalizeDedupKey(dedupKey),
                metadata,
                now,
                now
        );
        ScheduleRecord stored = scheduleStore.create(record, quotas);
        emitUpdated(stored, effectivePrincipal, now);
        if (stored.status() == ScheduleStatus.ACTIVE) {
            signalPoller();
        }
        return stored;
    }

    private void emitUpdated(ScheduleRecord record, Principal principal, Instant now) {
        runtime.emitRuntimeEvent(record.sessionId(), principal, new AgentEvent.ScheduleUpdated(
                record.sessionId(), record.scheduleId(), record.kind().name(),
                record.status().name(), record.nextRunAt(), now));
    }

    private int resolveMaxFires(Integer requested) {
        if (requested == null || requested <= 0) {
            return defaultMaxFires;
        }
        return Math.min(requested, defaultMaxFires);
    }

    private Duration resolveTtl(Duration requested) {
        if (requested == null || requested.isZero() || requested.isNegative()) {
            return defaultTtl;
        }
        return requested.compareTo(defaultTtl) > 0 ? defaultTtl : requested;
    }

    private long resolveJitterMs(Long requested) {
        if (requested == null || requested < 0L) {
            return defaultJitterMaxMs;
        }
        return requested;
    }

    private static long computeJitterMs(long jitterMaxMs) {
        if (jitterMaxMs <= 0L) {
            return 0L;
        }
        return ThreadLocalRandom.current().nextLong(jitterMaxMs + 1L);
    }

    static long computeBackoffSeconds(int consecutiveFailures) {
        int shift = Math.min(10, Math.max(0, consecutiveFailures - 1));
        long backoff = 5L * (1L << shift);
        return Math.min(MAX_BACKOFF_SECONDS, backoff);
    }

    static String formatWakeupMessage(ScheduleRecord record, int fireCount, Instant firedAt) {
        String safePrompt = escapeWakeupPrompt(record.prompt());
        return "<scheduled-wakeup schedule_id=\"" + record.scheduleId()
                + "\" kind=\"" + record.kind().name()
                + "\" fire_count=\"" + fireCount
                + "\" fired_at=\"" + firedAt + "\">\n"
                + safePrompt
                + "\n</scheduled-wakeup>";
    }

    static String escapeWakeupPrompt(String prompt) {
        if (prompt == null || prompt.isEmpty()) {
            return "";
        }
        return CLOSING_WAKEUP_TAG.matcher(prompt).replaceAll("<\\\\/scheduled-wakeup>");
    }

    private static boolean isAuthorized(ScheduleRecord record, String sessionId, Principal principal) {
        if (!Objects.equals(record.sessionId(), sessionId)) {
            return false;
        }
        if (!Objects.equals(record.tenantId(), principal.tenantId())) {
            return false;
        }
        return Objects.equals(record.principalId(), principal.id());
    }

    private static Principal effectivePrincipal(Principal principal) {
        return principal != null ? principal : Principal.anonymous();
    }

    private static Principal reconstructPrincipal(ScheduleRecord record) {
        String pid = record.principalId() != null ? record.principalId() : Principal.anonymous().id();
        String tid = record.tenantId() != null ? record.tenantId() : Principal.anonymous().tenantId();
        return new Principal(pid, tid, Map.of());
    }

    private static String normalizeDedupKey(String dedupKey) {
        return (dedupKey == null || dedupKey.isBlank()) ? null : dedupKey.trim();
    }

    private static String errorMessageOf(Throwable ex) {
        if (ex == null) {
            return "Delivery failed";
        }
        return (ex.getMessage() != null && !ex.getMessage().isBlank())
                ? ex.getMessage()
                : ex.getClass().getSimpleName();
    }

    private static void requireNonBlankPrompt(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("Schedule prompt must not be blank");
        }
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("ScheduleDispatcher is closed");
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        signalPoller();
        Thread poller = this.pollerThread;
        this.pollerThread = null;
        if (poller != null) {
            poller.interrupt();
        }
        closeQuietly(wakeupSubscription);
        closeQuietly(healthSubscription);
        wakeupSubscription = null;
        healthSubscription = null;
        closeQuietly(injectSubscription);
        closeQuietly(humanTurnSubscription);
        closeQuietly(runtimeEventSubscription);
    }

    private static void closeQuietly(AutoCloseable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Exception ignored) {
                // Best-effort cleanup
            }
        }
    }

    private record NextScheduleState(ScheduleStatus status, Instant nextRunAt) {}

    public static final class Builder {
        private final AgentRuntime runtime;
        private DurableTurnRuntime durableTurnRuntime;
        private ScheduleStore scheduleStore;
        private BackgroundTaskStore backgroundTaskStore;
        private ScheduleQuotas quotas = ScheduleQuotas.defaults();
        private Duration pollInterval = DEFAULT_POLL_INTERVAL;
        private boolean pollIntervalExplicit = false;
        private Duration maxPollInterval;
        private boolean scheduleNotifyEnabled = true;
        private ScheduleWakeupChannel wakeupChannel;
        private Duration notifiedMaxPollInterval;
        private Duration claimLease = Duration.ofSeconds(30);
        private Duration minInterval = Duration.ofSeconds(10);
        private Duration defaultTtl = Duration.ofDays(7);
        private Duration maxFutureHorizon;
        private int defaultMaxFires = 100;
        private long defaultJitterMaxMs = 5000L;
        private int maxFailures = 5;
        private int maxAutonomousWakeupsWithoutHumanInput = DEFAULT_MAX_AUTONOMOUS_WAKEUPS;
        private int batchLimit = 32;
        private Clock clock = Clock.systemUTC();
        private boolean explicitClock = false;
        private BiConsumer<ScheduleRecord, WakeupOutcome> outcomeListener;
        private boolean autoStart = true;

        private Builder(AgentRuntime runtime) {
            this.runtime = Objects.requireNonNull(runtime, "runtime");
        }

        /**
         * Configures a {@link DurableTurnRuntime} so fired schedules submit idempotent durable
         * turns ({@code idempotencyKey = "sched:" + scheduleId + ":" + fireCount}) instead of
         * ephemeral single-attempt wakeups (RFC-028 §3.2).
         */
        public Builder durableTurnRuntime(DurableTurnRuntime durableTurnRuntime) {
            this.durableTurnRuntime = durableTurnRuntime;
            return this;
        }

        public Builder scheduleStore(ScheduleStore scheduleStore) {
            this.scheduleStore = scheduleStore;
            return this;
        }

        public Builder backgroundTaskStore(BackgroundTaskStore backgroundTaskStore) {
            this.backgroundTaskStore = backgroundTaskStore;
            return this;
        }

        public Builder quotas(ScheduleQuotas quotas) {
            this.quotas = Objects.requireNonNull(quotas, "quotas");
            return this;
        }

        public Builder pollInterval(Duration pollInterval) {
            if (pollInterval != null && (pollInterval.isZero() || pollInterval.isNegative())) {
                throw new IllegalArgumentException("pollInterval must be positive");
            }
            if (pollInterval != null) {
                this.pollInterval = pollInterval;
                this.pollIntervalExplicit = true;
            }
            return this;
        }

        public Builder maxPollInterval(Duration maxPollInterval) {
            Objects.requireNonNull(maxPollInterval, "maxPollInterval");
            if (maxPollInterval.isZero() || maxPollInterval.isNegative()) {
                throw new IllegalArgumentException("maxPollInterval must be positive");
            }
            this.maxPollInterval = maxPollInterval;
            return this;
        }

        public Builder scheduleNotifyEnabled(boolean scheduleNotifyEnabled) {
            this.scheduleNotifyEnabled = scheduleNotifyEnabled;
            return this;
        }

        public Builder scheduleWakeupChannel(ScheduleWakeupChannel wakeupChannel) {
            this.wakeupChannel = wakeupChannel;
            return this;
        }

        public Builder notifiedMaxPollInterval(Duration notifiedMaxPollInterval) {
            Objects.requireNonNull(notifiedMaxPollInterval, "notifiedMaxPollInterval");
            if (notifiedMaxPollInterval.isZero() || notifiedMaxPollInterval.isNegative()) {
                throw new IllegalArgumentException("notifiedMaxPollInterval must be positive");
            }
            this.notifiedMaxPollInterval = notifiedMaxPollInterval;
            return this;
        }

        public Builder claimLease(Duration claimLease) {
            if (claimLease != null && (claimLease.isZero() || claimLease.isNegative())) {
                throw new IllegalArgumentException("claimLease must be positive");
            }
            this.claimLease = claimLease;
            return this;
        }

        public Builder minInterval(Duration minInterval) {
            if (minInterval != null && (minInterval.isZero() || minInterval.isNegative())) {
                throw new IllegalArgumentException("minInterval must be positive");
            }
            this.minInterval = minInterval;
            return this;
        }

        public Builder defaultTtl(Duration defaultTtl) {
            if (defaultTtl != null && (defaultTtl.isZero() || defaultTtl.isNegative())) {
                throw new IllegalArgumentException("defaultTtl must be positive");
            }
            this.defaultTtl = defaultTtl;
            return this;
        }

        public Builder maxFutureHorizon(Duration maxFutureHorizon) {
            if (maxFutureHorizon != null && (maxFutureHorizon.isZero() || maxFutureHorizon.isNegative())) {
                throw new IllegalArgumentException("maxFutureHorizon must be positive");
            }
            this.maxFutureHorizon = maxFutureHorizon;
            return this;
        }

        public Builder defaultMaxFires(int defaultMaxFires) {
            if (defaultMaxFires <= 0) {
                throw new IllegalArgumentException("defaultMaxFires must be positive");
            }
            this.defaultMaxFires = defaultMaxFires;
            return this;
        }

        public Builder defaultJitterMaxMs(long defaultJitterMaxMs) {
            if (defaultJitterMaxMs < 0L) {
                throw new IllegalArgumentException("defaultJitterMaxMs must be >= 0");
            }
            this.defaultJitterMaxMs = defaultJitterMaxMs;
            return this;
        }

        public Builder maxFailures(int maxFailures) {
            if (maxFailures <= 0) {
                throw new IllegalArgumentException("maxFailures must be positive");
            }
            this.maxFailures = maxFailures;
            return this;
        }

        public Builder maxAutonomousWakeupsWithoutHumanInput(int maxAutonomousWakeupsWithoutHumanInput) {
            if (maxAutonomousWakeupsWithoutHumanInput <= 0) {
                throw new IllegalArgumentException("maxAutonomousWakeupsWithoutHumanInput must be positive");
            }
            this.maxAutonomousWakeupsWithoutHumanInput = maxAutonomousWakeupsWithoutHumanInput;
            return this;
        }

        public Builder batchLimit(int batchLimit) {
            if (batchLimit <= 0) {
                throw new IllegalArgumentException("batchLimit must be positive");
            }
            this.batchLimit = batchLimit;
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            this.explicitClock = true;
            return this;
        }

        public Builder outcomeListener(BiConsumer<ScheduleRecord, WakeupOutcome> outcomeListener) {
            this.outcomeListener = outcomeListener;
            return this;
        }

        public Builder autoStart(boolean autoStart) {
            this.autoStart = autoStart;
            return this;
        }

        public ScheduleDispatcher build() {
            return new ScheduleDispatcher(this);
        }
    }
}
