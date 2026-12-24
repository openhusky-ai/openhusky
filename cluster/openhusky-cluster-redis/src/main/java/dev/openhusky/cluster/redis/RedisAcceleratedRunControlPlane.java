package dev.openhusky.cluster.redis;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.cluster.RunControlPlane;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Redis Pub/Sub accelerator decorating a durable {@link RunControlPlane} (RFC-031 §3.2).
 *
 * <p>All durable mutations, idempotency, two-phase command consumption, and approval claims
 * forward verbatim (including incarnation-scoped overloads) to the wrapped delegate.
 * Redis carries ONLY ephemeral wakeups on {@code Pch:ctrl:S}. Subscribing NEVER activates the
 * delegate's JDBC 200ms poller; instead each active session maintains a single multiplexed
 * subscription plus staggered non-reentrant fallback checks ({@code 5s} healthy / {@code 500ms}
 * degraded), dropping to zero polling when no subscribers remain.</p>
 */
public final class RedisAcceleratedRunControlPlane implements RunControlPlane, AutoCloseable {

    public static final Duration DEFAULT_CHECK_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_FALLBACK_POLL_INTERVAL = Duration.ofMillis(500);

    private static final Logger LOG = LoggerFactory.getLogger(RedisAcceleratedRunControlPlane.class);

    private final RunControlPlane delegate;
    private final RedisConnectionProvider connectionProvider;
    private final RedisPubSubHub pubSubHub;
    private final RedisKeySchema keySchema;
    private final RedisOverlayMetrics metrics;
    private final Duration checkInterval;
    private final Duration fallbackPollInterval;
    private final boolean closeDelegateOnClose;

    private final ConcurrentHashMap<String, SessionSub> sessions = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor fallbackScheduler;
    private final ExecutorService nudgeExecutor;
    private final AutoCloseable healthRegistration;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public RedisAcceleratedRunControlPlane(
            RunControlPlane delegate,
            RedisConnectionProvider connectionProvider,
            RedisPubSubHub pubSubHub,
            RedisKeySchema keySchema,
            RedisOverlayMetrics metrics,
            Duration checkInterval,
            Duration fallbackPollInterval,
            boolean closeDelegateOnClose
    ) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider");
        this.pubSubHub = Objects.requireNonNull(pubSubHub, "pubSubHub");
        this.keySchema = Objects.requireNonNull(keySchema, "keySchema");
        this.metrics = metrics != null ? metrics : new RedisOverlayMetrics();
        this.checkInterval = requirePositive(checkInterval, "checkInterval");
        this.fallbackPollInterval = requirePositive(fallbackPollInterval, "fallbackPollInterval");
        this.closeDelegateOnClose = closeDelegateOnClose;
        ScheduledThreadPoolExecutor sched = new ScheduledThreadPoolExecutor(1,
                HuskyExecutors.newThreadFactory("openhusky-redis-ctrl-fallback-", 0L));
        sched.setRemoveOnCancelPolicy(true);
        this.fallbackScheduler = sched;
        this.nudgeExecutor = HuskyExecutors.newVirtualOrCachedExecutor("openhusky-redis-ctrl-nudge-");
        this.healthRegistration = this.pubSubHub.onHealthChange(this::rescheduleAllActiveSessions);
    }

    public RunControlPlane delegate() {
        return delegate;
    }

    public int activeSubscriptionCount() {
        return sessions.size();
    }

    @Override
    public void publish(Command command) {
        boolean newlyRecorded = delegate.publishIdempotent(command);
        if (newlyRecorded) {
            emitNudgeBestEffort(command.sessionId());
        }
    }

    @Override
    public boolean publishIdempotent(Command command) {
        boolean newlyRecorded = delegate.publishIdempotent(command);
        if (newlyRecorded) {
            emitNudgeBestEffort(command.sessionId());
        }
        return newlyRecorded;
    }

    private void emitNudgeBestEffort(String sessionId) {
        // Trigger local coalesced async nudge immediately (never blocks publisher on DB lookup).
        SessionSub local = sessions.get(sessionId);
        if (local != null) {
            local.scheduleNudge(false);
        }
        try {
            connectionProvider.publish(keySchema.controlChannel(sessionId), "1");
        } catch (RuntimeException ex) {
            metrics.incControlPublishFailures();
            LOG.debug("Best-effort Redis control nudge failed (command already committed): {}", ex.getMessage());
        }
    }

    @Override
    public AutoCloseable subscribeNudge(String sessionId, Runnable onNudge) {
        Objects.requireNonNull(sessionId, "sessionId");
        Objects.requireNonNull(onNudge, "onNudge");
        if (closed.get()) {
            return () -> {};
        }

        AtomicBoolean isNew = new AtomicBoolean(false);
        SessionSub sub = sessions.compute(sessionId, (id, existing) -> {
            if (existing != null && !existing.closed.get()) {
                existing.listeners.add(onNudge);
                return existing;
            }
            isNew.set(true);
            SessionSub created = new SessionSub(id);
            created.listeners.add(onNudge);
            return created;
        });

        if (isNew.get()) {
            // Never throw Redis connection errors to a worker that already claimed a turn.
            try {
                RedisPubSubHub.Subscription hubSub = pubSubHub.subscribe(
                        keySchema.controlChannel(sessionId),
                        ignored -> sub.scheduleNudge(false),
                        () -> sub.scheduleNudge(true));
                sub.setHubSubscription(hubSub);
            } catch (RuntimeException ex) {
                LOG.debug("Control nudge Redis subscribe degraded; local fallback active: {}", ex.getMessage());
            }
            sub.scheduleNextFallback(true);
        } else {
            // Catch up new listener asynchronously
            sub.scheduleNudge(true);
        }

        AtomicBoolean unsubscribed = new AtomicBoolean(false);
        return () -> {
            if (!unsubscribed.compareAndSet(false, true)) {
                return;
            }
            boolean remove = false;
            sessions.computeIfPresent(sessionId, (id, existing) -> {
                if (existing != sub) {
                    return existing;
                }
                existing.listeners.remove(onNudge);
                if (existing.listeners.isEmpty()) {
                    existing.markClosed();
                    return null;
                }
                return existing;
            });
        };
    }

    // --- Full forwarding of every RunControlPlane method & overload ---

    @Override
    public List<Command.Steer> drainSteer(String sessionId) {
        return delegate.drainSteer(sessionId);
    }

    @Override
    public List<Command.Inject> drainInject(String sessionId) {
        return delegate.drainInject(sessionId);
    }

    @Override
    public void discardAbortableInjects(String sessionId) {
        delegate.discardAbortableInjects(sessionId);
    }

    @Override
    public void releaseConsumedInject(String sessionId, String commandId) {
        delegate.releaseConsumedInject(sessionId, commandId);
    }

    @Override
    public void unclaimInjects(String sessionId, List<Command.Inject> injects) {
        delegate.unclaimInjects(sessionId, injects);
    }

    @Override
    public List<Command.Steer> claimSteerInFlight(String sessionId, String targetTurnId, long generation) {
        return delegate.claimSteerInFlight(sessionId, targetTurnId, generation);
    }

    @Override
    public List<Command.Inject> claimInjectInFlight(String sessionId, String targetTurnId, long generation) {
        return delegate.claimInjectInFlight(sessionId, targetTurnId, generation);
    }

    @Override
    public int commitInFlightCommands(String sessionId, Collection<String> commandIds, long generation) {
        return delegate.commitInFlightCommands(sessionId, commandIds, generation);
    }

    @Override
    public int releaseInFlightForStaleGeneration(
            String sessionId, String targetTurnId, long currentGeneration,
            Collection<String> alreadyCommittedCommandIds) {
        return delegate.releaseInFlightForStaleGeneration(
                sessionId, targetTurnId, currentGeneration, alreadyCommittedCommandIds);
    }

    @Override
    public int cancelTargetedForTurn(String sessionId, String targetTurnId) {
        return delegate.cancelTargetedForTurn(sessionId, targetTurnId);
    }

    @Override
    public List<Command.Steer> claimSteerInFlight(
            String sessionId, String targetTurnId, String incarnation, long generation) {
        return delegate.claimSteerInFlight(sessionId, targetTurnId, incarnation, generation);
    }

    @Override
    public List<Command.Inject> claimInjectInFlight(
            String sessionId, String targetTurnId, String incarnation, long generation) {
        return delegate.claimInjectInFlight(sessionId, targetTurnId, incarnation, generation);
    }

    @Override
    public int cancelTargetedForTurn(String sessionId, String targetTurnId, String incarnation) {
        return delegate.cancelTargetedForTurn(sessionId, targetTurnId, incarnation);
    }

    @Override
    public Optional<Command.Abort> pollAbort(String sessionId, String runId, String incarnation) {
        return delegate.pollAbort(sessionId, runId, incarnation);
    }

    @Override
    public int releaseInFlightForStaleGeneration(
            String sessionId, String targetTurnId, String incarnation, long generation,
            Collection<String> committed) {
        return delegate.releaseInFlightForStaleGeneration(
                sessionId, targetTurnId, incarnation, generation, committed);
    }

    @Override
    public Optional<Command.FollowUp> pollFollowUp(String sessionId) {
        return delegate.pollFollowUp(sessionId);
    }

    @Override
    public Optional<Command.Abort> pollAbort(String sessionId, String runId) {
        return delegate.pollAbort(sessionId, runId);
    }

    @Override
    public boolean tryClaimApproval(String sessionId, String approvalId, String ownerId) {
        return delegate.tryClaimApproval(sessionId, approvalId, ownerId);
    }

    @Override
    public boolean markApprovalCancelled(String sessionId, String approvalId, String actorId) {
        return delegate.markApprovalCancelled(sessionId, approvalId, actorId);
    }

    @Override
    public boolean isApprovalCancelled(String sessionId, String approvalId) {
        return delegate.isApprovalCancelled(sessionId, approvalId);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            healthRegistration.close();
        } catch (Exception ignored) {
            // Best-effort cleanup
        }
        for (SessionSub sub : sessions.values()) {
            sub.markClosed();
        }
        sessions.clear();
        fallbackScheduler.shutdownNow();
        HuskyExecutors.close(nudgeExecutor);
        if (closeDelegateOnClose && delegate instanceof AutoCloseable closeable) {
            try {
                closeable.close();
            } catch (Exception ex) {
                LOG.error("Failed to close wrapped RunControlPlane delegate", ex);
            }
        }
    }

    private void rescheduleAllActiveSessions() {
        if (closed.get()) {
            return;
        }
        for (SessionSub sub : sessions.values()) {
            if (!sub.closed.get()) {
                sub.scheduleNextFallback(false);
                if (pubSubHub.isHealthy()) {
                    sub.scheduleNudge(true);
                }
            }
        }
    }

    private Duration currentInterval() {
        return pubSubHub.isHealthy() ? checkInterval : fallbackPollInterval;
    }

    private static Duration requirePositive(Duration d, String name) {
        Objects.requireNonNull(d, name);
        if (d.isZero() || d.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive: " + d);
        }
        return d;
    }

    private final class SessionSub {
        final String sessionId;
        final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
        final AtomicBoolean closed = new AtomicBoolean(false);
        final ReentrantLock lock = new ReentrantLock();
        RedisPubSubHub.Subscription hubSub;
        ScheduledFuture<?> fallbackFuture;
        boolean running;
        boolean pending;

        SessionSub(String sessionId) {
            this.sessionId = sessionId;
        }

        void setHubSubscription(RedisPubSubHub.Subscription sub) {
            boolean closeNow;
            lock.lock();
            try {
                if (closed.get()) {
                    closeNow = true;
                } else {
                    this.hubSub = sub;
                    closeNow = false;
                }
            } finally {
                lock.unlock();
            }
            if (closeNow && sub != null) {
                sub.close();
            }
        }

        void scheduleNudge(boolean fromFallbackOrCatchUp) {
            if (closed.get()) {
                return;
            }
            boolean start = false;
            lock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                if (running) {
                    // Coalesce concurrent nudges per session (non-reentrant).
                    pending = true;
                    return;
                }
                running = true;
                start = true;
            } finally {
                lock.unlock();
            }
            if (start) {
                try {
                    nudgeExecutor.execute(() -> runDrain(fromFallbackOrCatchUp));
                } catch (RejectedExecutionException ignored) {
                    lock.lock();
                    try {
                        running = false;
                    } finally {
                        lock.unlock();
                    }
                }
            }
        }

        private void runDrain(boolean isFallback) {
            boolean first = isFallback;
            while (true) {
                if (closed.get()) {
                    lock.lock();
                    try {
                        running = false;
                        pending = false;
                    } finally {
                        lock.unlock();
                    }
                    return;
                }
                if (first) {
                    metrics.incControlFallbackPolls();
                }
                for (Runnable listener : listeners) {
                    if (closed.get()) {
                        break;
                    }
                    try {
                        listener.run();
                    } catch (RuntimeException ex) {
                        LOG.error("Control nudge listener threw exception", ex);
                    }
                }
                lock.lock();
                try {
                    if (!pending || closed.get()) {
                        running = false;
                        pending = false;
                        return;
                    }
                    pending = false;
                    first = false;
                } finally {
                    lock.unlock();
                }
            }
        }

        void scheduleNextFallback(boolean stagger) {
            if (closed.get() || RedisAcceleratedRunControlPlane.this.closed.get()) {
                return;
            }
            long baseMs = Math.max(10L, currentInterval().toMillis());
            long delayMs = stagger && baseMs > 20L
                    ? Math.max(10L, ThreadLocalRandom.current().nextLong(baseMs / 2, baseMs + 1))
                    : baseMs;
            lock.lock();
            try {
                if (closed.get()) {
                    return;
                }
                if (fallbackFuture != null) {
                    fallbackFuture.cancel(false);
                }
                try {
                    fallbackFuture = fallbackScheduler.schedule(() -> {
                        if (closed.get() || RedisAcceleratedRunControlPlane.this.closed.get()) {
                            return;
                        }
                        scheduleNudge(true);
                        scheduleNextFallback(false);
                    }, delayMs, TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException ignored) {
                    // Shutting down
                }
            } finally {
                lock.unlock();
            }
        }

        void markClosed() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            RedisPubSubHub.Subscription subToClose;
            lock.lock();
            try {
                subToClose = this.hubSub;
                this.hubSub = null;
                if (fallbackFuture != null) {
                    fallbackFuture.cancel(false);
                    fallbackFuture = null;
                }
                pending = false;
            } finally {
                lock.unlock();
            }
            if (subToClose != null) {
                subToClose.close();
            }
        }
    }
}
