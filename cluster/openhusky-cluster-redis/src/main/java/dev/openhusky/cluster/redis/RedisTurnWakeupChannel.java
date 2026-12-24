package dev.openhusky.cluster.redis;

import dev.openhusky.ai.util.HuskyExecutors;
import dev.openhusky.core.durable.TurnWakeupChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Redis Pub/Sub implementation of {@link TurnWakeupChannel} (RFC-031 §3.3).
 *
 * <ul>
 *   <li>{@link #publishWorkAvailable()} coalesces bursts inside the publishing process with a
 *       default {@code 10ms} window.</li>
 *   <li>{@link #publishTurnTerminal(String)} routes directly to {@code Pch:turn:term:R} without
 *       global throttling.</li>
 *   <li>All notifications remain strictly advisory hints; {@code TurnStore} stays authoritative.</li>
 * </ul>
 */
public final class RedisTurnWakeupChannel implements TurnWakeupChannel {

    public static final Duration DEFAULT_WORK_COALESCE_WINDOW = Duration.ofMillis(10);

    private static final Logger LOG = LoggerFactory.getLogger(RedisTurnWakeupChannel.class);

    private final RedisConnectionProvider connectionProvider;
    private final RedisPubSubHub pubSubHub;
    private final RedisKeySchema keySchema;
    private final RedisOverlayMetrics metrics;
    private final long workCoalesceNanos;

    private final ReentrantLock workLock = new ReentrantLock();
    private final ScheduledThreadPoolExecutor scheduler;
    private ScheduledFuture<?> pendingWorkFlush;
    private boolean workDirty;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public RedisTurnWakeupChannel(
            RedisConnectionProvider connectionProvider,
            RedisPubSubHub pubSubHub,
            RedisKeySchema keySchema,
            RedisOverlayMetrics metrics
    ) {
        this(connectionProvider, pubSubHub, keySchema, metrics, DEFAULT_WORK_COALESCE_WINDOW);
    }

    public RedisTurnWakeupChannel(
            RedisConnectionProvider connectionProvider,
            RedisPubSubHub pubSubHub,
            RedisKeySchema keySchema,
            RedisOverlayMetrics metrics,
            Duration workCoalesceWindow
    ) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider");
        this.pubSubHub = Objects.requireNonNull(pubSubHub, "pubSubHub");
        this.keySchema = Objects.requireNonNull(keySchema, "keySchema");
        this.metrics = metrics != null ? metrics : new RedisOverlayMetrics();
        Duration window = workCoalesceWindow != null ? workCoalesceWindow : DEFAULT_WORK_COALESCE_WINDOW;
        if (window.isNegative()) {
            throw new IllegalArgumentException("workCoalesceWindow must not be negative: " + window);
        }
        this.workCoalesceNanos = window.toNanos();
        ScheduledThreadPoolExecutor exec = new ScheduledThreadPoolExecutor(1,
                HuskyExecutors.newThreadFactory("openhusky-redis-wakeup-", 0L));
        exec.setRemoveOnCancelPolicy(true);
        this.scheduler = exec;
    }

    @Override
    public void publishWorkAvailable() {
        if (closed.get()) {
            return;
        }
        if (workCoalesceNanos == 0L) {
            sendWorkPublishNow();
            return;
        }
        workLock.lock();
        try {
            if (closed.get()) {
                return;
            }
            if (workDirty) {
                metrics.incWakeupWorkCoalesced();
                return;
            }
            workDirty = true;
            try {
                pendingWorkFlush = scheduler.schedule(this::flushWorkPublish, workCoalesceNanos, TimeUnit.NANOSECONDS);
            } catch (RejectedExecutionException ignored) {
                workDirty = false;
            }
        } finally {
            workLock.unlock();
        }
    }

    private void flushWorkPublish() {
        workLock.lock();
        try {
            if (!workDirty || closed.get()) {
                return;
            }
            workDirty = false;
            pendingWorkFlush = null;
        } finally {
            workLock.unlock();
        }
        sendWorkPublishNow();
    }

    private void sendWorkPublishNow() {
        try {
            connectionProvider.publish(keySchema.turnWorkChannel(), "1");
            metrics.incWakeupWorkPublished();
        } catch (RuntimeException ex) {
            LOG.debug("Best-effort Redis work wakeup failed: {}", ex.getMessage());
        }
    }

    @Override
    public void publishTurnTerminal(String turnId) {
        if (closed.get() || turnId == null || turnId.isEmpty()) {
            return;
        }
        try {
            connectionProvider.publish(keySchema.turnTerminalChannel(turnId), "1");
            metrics.incWakeupTerminalPublished();
        } catch (RuntimeException ex) {
            LOG.debug("Best-effort Redis turn terminal wakeup failed: {}", ex.getMessage());
        }
    }

    @Override
    public AutoCloseable subscribeWorkAvailable(Runnable onWorkAvailable) {
        Objects.requireNonNull(onWorkAvailable, "onWorkAvailable");
        if (closed.get()) {
            return () -> {};
        }
        return pubSubHub.subscribe(
                keySchema.turnWorkChannel(),
                ignored -> onWorkAvailable.run(),
                onWorkAvailable);
    }

    @Override
    public AutoCloseable subscribeTurnTerminal(String turnId, Runnable onTerminal) {
        Objects.requireNonNull(onTerminal, "onTerminal");
        if (closed.get() || turnId == null || turnId.isEmpty()) {
            return () -> {};
        }
        return pubSubHub.subscribe(
                keySchema.turnTerminalChannel(turnId),
                ignored -> onTerminal.run(),
                onTerminal);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        workLock.lock();
        try {
            workDirty = false;
            if (pendingWorkFlush != null) {
                pendingWorkFlush.cancel(false);
                pendingWorkFlush = null;
            }
        } finally {
            workLock.unlock();
        }
        scheduler.shutdownNow();
    }
}
