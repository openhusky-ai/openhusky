package dev.openhusky.cluster.redis;

import dev.openhusky.core.schedule.ScheduleWakeupChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 复用 {@link RedisPubSubHub} 与部署前缀的定时任务变更通知通道（RFC-031 §3.3.1）。
 *
 * <p>仅在 {@code Pch:schedule:changed} 完成 SUBSCRIBE ACK、首次补查且共享 Hub 健康时
 * 才报告 {@link #isHealthy()} 为 {@code true}。写入端可独立调用 {@link #publishScheduleChanged()}
 * 而不启动任何订阅或调度线程。</p>
 */
public final class RedisScheduleWakeupChannel implements ScheduleWakeupChannel {

    private static final Logger LOG = LoggerFactory.getLogger(RedisScheduleWakeupChannel.class);

    private final RedisConnectionProvider connectionProvider;
    private final RedisPubSubHub pubSubHub;
    private final RedisOverlayMetrics metrics;
    private final String channel;
    private final CopyOnWriteArrayList<SubState> subscriptions = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Runnable> healthListeners = new CopyOnWriteArrayList<>();
    private final AutoCloseable hubHealthSub;
    private final AtomicBoolean lastEffectiveHealthy = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    public RedisScheduleWakeupChannel(
            RedisConnectionProvider connectionProvider,
            RedisPubSubHub pubSubHub,
            RedisKeySchema keySchema,
            RedisOverlayMetrics metrics
    ) {
        this.connectionProvider = Objects.requireNonNull(connectionProvider, "connectionProvider");
        this.pubSubHub = Objects.requireNonNull(pubSubHub, "pubSubHub");
        this.metrics = metrics != null ? metrics : new RedisOverlayMetrics();
        this.channel = Objects.requireNonNull(keySchema, "keySchema").scheduleChangedChannel();
        this.hubHealthSub = this.pubSubHub.onHealthChange(this::onHubHealthChange);
    }

    @Override
    public void publishScheduleChanged() {
        if (closed.get()) {
            return;
        }
        try {
            connectionProvider.publish(channel, "1");
            metrics.incScheduleChangedPublished();
        } catch (RuntimeException ex) {
            metrics.incScheduleChangedPublishFailures();
            LOG.debug("Best-effort Redis schedule change notification failed: {}", ex.getMessage());
        }
    }

    @Override
    public AutoCloseable subscribeScheduleChanged(Runnable onChanged) {
        Objects.requireNonNull(onChanged, "onChanged");
        if (closed.get()) {
            return () -> {};
        }
        SubState state = new SubState();
        state.subscription = pubSubHub.subscribe(
                channel,
                ignored -> {
                    if (!closed.get()) {
                        onChanged.run();
                    }
                },
                () -> onChannelCatchUp(state, onChanged)
        );
        subscriptions.add(state);
        if (closed.get()) {
            state.close();
        } else {
            notifyHealthIfChanged();
        }
        return state;
    }

    @Override
    public boolean isHealthy() {
        return !closed.get() && pubSubHub.isHealthy() && hasReadySubscription();
    }

    @Override
    public AutoCloseable onHealthChange(Runnable onHealthChange) {
        Objects.requireNonNull(onHealthChange, "onHealthChange");
        if (closed.get()) {
            return () -> {};
        }
        healthListeners.add(onHealthChange);
        return () -> healthListeners.remove(onHealthChange);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (SubState state : subscriptions) {
            state.close();
        }
        try {
            hubHealthSub.close();
        } catch (Exception ignored) {
            // Best-effort cleanup
        }
        notifyHealthIfChanged();
        healthListeners.clear();
    }

    private void onChannelCatchUp(SubState state, Runnable onChanged) {
        if (closed.get()) {
            return;
        }
        if (pubSubHub.isChannelAcked(channel)) {
            state.ready.set(true);
            notifyHealthIfChanged();
        }
        // 订阅确认或重连补查后通知调度器重新读取计划。
        onChanged.run();
    }

    private void onHubHealthChange() {
        if (closed.get()) {
            return;
        }
        if (!pubSubHub.isHealthy()) {
            for (SubState state : subscriptions) {
                state.ready.set(false);
            }
        }
        notifyHealthIfChanged();
    }

    private boolean hasReadySubscription() {
        for (SubState state : subscriptions) {
            if (state.ready.get()) {
                return true;
            }
        }
        return false;
    }

    private void notifyHealthIfChanged() {
        boolean current = isHealthy();
        boolean prev = lastEffectiveHealthy.getAndSet(current);
        if (prev != current) {
            for (Runnable listener : healthListeners) {
                try {
                    listener.run();
                } catch (RuntimeException ex) {
                    LOG.debug("Redis schedule wakeup health listener failed: {}", ex.getMessage());
                }
            }
        }
    }

    private final class SubState implements AutoCloseable {
        final AtomicBoolean ready = new AtomicBoolean(false);
        RedisPubSubHub.Subscription subscription;

        @Override
        public void close() {
            if (subscriptions.remove(this)) {
                subscription.close();
                notifyHealthIfChanged();
            }
        }
    }
}
