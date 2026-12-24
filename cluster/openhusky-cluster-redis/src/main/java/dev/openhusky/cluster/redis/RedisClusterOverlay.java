package dev.openhusky.cluster.redis;

import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy.StepRateLimitBehavior;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy.TenantLimits;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.runtime.DurableInfrastructure;
import dev.openhusky.core.runtime.RuntimeInfrastructure;
import dev.openhusky.core.schedule.ScheduleWakeupChannel;

import java.time.Duration;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;

/**
 * Unified pure-Java facade assembling Redis acceleration components on top of a
 * {@link RuntimeInfrastructure} or {@link DurableInfrastructure} without exposing JDBC or AG-UI
 * types in its public signature (RFC-031 §4.1).
 *
 * <p>Calling {@link #close()} stops quota renewal, wakeup flushing, control fallback polling,
 * the shared {@link RedisPubSubHub}, and any owned {@link RedisConnectionProvider} without
 * closing caller-owned infrastructure or borrowed pools.</p>
 */
public final class RedisClusterOverlay implements AutoCloseable {

    private final RuntimeInfrastructure baseRuntime;
    private final DurableInfrastructure baseDurable;
    private final RedisConnectionProvider connectionProvider;
    private final boolean ownsConnectionProvider;
    private final RedisKeySchema keySchema;
    private final RedisOverlayMetrics metrics;
    private final RedisPubSubHub pubSubHub;
    private final RunControlPlane controlPlane;
    private final RedisAcceleratedRunControlPlane acceleratedControlPlane;
    private final TurnWakeupChannel turnWakeupChannel;
    private final RedisTurnWakeupChannel ownedTurnWakeupChannel;
    private final boolean scheduleNotifyEnabled;
    private final ScheduleWakeupChannel scheduleWakeupChannel;
    private final RedisScheduleWakeupChannel ownedScheduleWakeupChannel;
    private final QuotaPolicy quotaPolicy;
    private final RedisTenantQuotaPolicy ownedQuotaPolicy;
    private final Duration streamCheckInterval;
    private final Duration streamFallbackPollInterval;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private RedisClusterOverlay(Builder builder) {
        this.baseRuntime = builder.baseRuntime;
        this.baseDurable = builder.baseDurable;
        this.keySchema = new RedisKeySchema(builder.keyPrefix);
        this.metrics = builder.metrics != null ? builder.metrics : new RedisOverlayMetrics();
        this.streamCheckInterval = builder.eventStreamCheckInterval;
        this.streamFallbackPollInterval = builder.eventStreamFallbackPollInterval;

        if (builder.connectionProvider != null) {
            this.connectionProvider = builder.connectionProvider;
            this.ownsConnectionProvider = false;
        } else {
            this.connectionProvider = RedisConnectionProvider.create(
                    Objects.requireNonNull(builder.clientConfig, "clientConfig or connectionProvider required"));
            this.ownsConnectionProvider = true;
        }

        this.pubSubHub = new RedisPubSubHub(this.connectionProvider, this.metrics);

        if (builder.controlPlaneNudgeEnabled) {
            this.acceleratedControlPlane = new RedisAcceleratedRunControlPlane(
                    this.baseRuntime.controlPlane(),
                    this.connectionProvider,
                    this.pubSubHub,
                    this.keySchema,
                    this.metrics,
                    builder.controlPlaneCheckInterval,
                    builder.controlPlaneFallbackPollInterval,
                    false
            );
            this.controlPlane = this.acceleratedControlPlane;
        } else {
            this.acceleratedControlPlane = null;
            this.controlPlane = this.baseRuntime.controlPlane();
        }

        if (builder.turnWakeupEnabled) {
            this.ownedTurnWakeupChannel = new RedisTurnWakeupChannel(
                    this.connectionProvider,
                    this.pubSubHub,
                    this.keySchema,
                    this.metrics,
                    builder.wakeupWorkCoalesceWindow
            );
            this.turnWakeupChannel = this.ownedTurnWakeupChannel;
        } else {
            this.ownedTurnWakeupChannel = null;
            this.turnWakeupChannel = this.baseDurable != null
                    ? this.baseDurable.turnStore().wakeupChannel().orElseGet(TurnWakeupChannel::noop)
                    : TurnWakeupChannel.noop();
        }

        this.scheduleNotifyEnabled = builder.scheduleNotifyEnabled;
        if (builder.scheduleNotifyEnabled) {
            this.ownedScheduleWakeupChannel = new RedisScheduleWakeupChannel(
                    this.connectionProvider,
                    this.pubSubHub,
                    this.keySchema,
                    this.metrics
            );
            this.scheduleWakeupChannel = this.ownedScheduleWakeupChannel;
        } else {
            this.ownedScheduleWakeupChannel = null;
            this.scheduleWakeupChannel = ScheduleWakeupChannel.noop();
        }

        if (builder.quotaLimits != null || builder.quotaLimitsResolver != null) {
            this.ownedQuotaPolicy = RedisTenantQuotaPolicy.builder(this.connectionProvider)
                    .keySchema(this.keySchema)
                    .metrics(this.metrics)
                    .defaultLimits(builder.quotaLimits)
                    .limitsResolver(builder.quotaLimitsResolver)
                    .countSubagentsTowardConcurrency(builder.countSubagentsTowardConcurrency)
                    .stepRateLimitBehavior(builder.stepRateLimitBehavior)
                    .failureMode(builder.quotaFailureMode)
                    .leaseTtl(builder.quotaLeaseTtl)
                    .resetZone(builder.quotaResetZone)
                    .build();
            this.quotaPolicy = this.ownedQuotaPolicy;
        } else {
            this.ownedQuotaPolicy = null;
            this.quotaPolicy = QuotaPolicy.unlimited();
        }
    }

    public static Builder builder(RuntimeInfrastructure base, RedisClientConfig config) {
        return new Builder(Objects.requireNonNull(base, "base"), null,
                Objects.requireNonNull(config, "config"), null);
    }

    public static Builder builder(RuntimeInfrastructure base, RedisConnectionProvider provider) {
        return new Builder(Objects.requireNonNull(base, "base"), null,
                null, Objects.requireNonNull(provider, "provider"));
    }

    public static Builder builder(DurableInfrastructure base, RedisClientConfig config) {
        Objects.requireNonNull(base, "base");
        return new Builder(base.runtime(), base, Objects.requireNonNull(config, "config"), null);
    }

    public static Builder builder(DurableInfrastructure base, RedisConnectionProvider provider) {
        Objects.requireNonNull(base, "base");
        return new Builder(base.runtime(), base, null, Objects.requireNonNull(provider, "provider"));
    }

    /**
     * Returns {@link RuntimeInfrastructure} with only {@code controlPlane} decorated; all other
     * references remain identical instances.
     */
    public RuntimeInfrastructure infrastructure() {
        ensureOpen();
        return new RuntimeInfrastructure(
                baseRuntime.sessionStore(),
                baseRuntime.leaseManager(),
                controlPlane,
                baseRuntime.approvalStore()
        );
    }

    /**
     * Returns {@link DurableInfrastructure} using {@link WakeupTurnStore} to forward every method
     * and override only {@code wakeupChannel()}, preserving the original {@code toolExecutionJournal}.
     *
     * @throws IllegalStateException if built with only a {@link RuntimeInfrastructure}
     */
    public DurableInfrastructure durableInfrastructure() {
        ensureOpen();
        if (baseDurable == null) {
            throw new IllegalStateException(
                    "durableInfrastructure() requires building RedisClusterOverlay with a DurableInfrastructure base");
        }
        TurnStore wrappedStore = (ownedTurnWakeupChannel != null)
                ? new WakeupTurnStore(baseDurable.turnStore(), ownedTurnWakeupChannel)
                : baseDurable.turnStore();
        return new DurableInfrastructure(infrastructure(), wrappedStore, baseDurable.toolExecutionJournal());
    }

    public RunControlPlane controlPlane() { return controlPlane; }
    public TurnWakeupChannel turnWakeupChannel() { return turnWakeupChannel; }
    public boolean scheduleNotifyEnabled() { return scheduleNotifyEnabled; }
    public ScheduleWakeupChannel scheduleWakeupChannel() { return scheduleWakeupChannel; }
    public QuotaPolicy quotaPolicy() { return quotaPolicy; }
    public String keyPrefix() { return keySchema.prefix(); }
    public RedisKeySchema keySchema() { return keySchema; }
    public RedisConnectionProvider connectionProvider() { return connectionProvider; }
    public RedisPubSubHub pubSubHub() { return pubSubHub; }
    public RedisOverlayMetrics metrics() { return metrics; }
    public SessionLeaseManager leaseManager() { return baseRuntime.leaseManager(); }
    public TurnStore turnStore() { return baseDurable != null ? baseDurable.turnStore() : null; }
    public Duration streamCheckInterval() { return streamCheckInterval; }
    public Duration streamFallbackPollInterval() { return streamFallbackPollInterval; }

    public boolean isClosed() {
        return closed.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        if (ownedQuotaPolicy != null) {
            ownedQuotaPolicy.close();
        }
        if (ownedScheduleWakeupChannel != null) {
            ownedScheduleWakeupChannel.close();
        }
        if (ownedTurnWakeupChannel != null) {
            ownedTurnWakeupChannel.close();
        }
        if (acceleratedControlPlane != null) {
            acceleratedControlPlane.close();
        }
        pubSubHub.close();
        if (ownsConnectionProvider) {
            connectionProvider.close();
        }
    }

    private void ensureOpen() {
        if (closed.get()) {
            throw new IllegalStateException("RedisClusterOverlay is closed");
        }
    }

    public static final class Builder {
        private final RuntimeInfrastructure baseRuntime;
        private final DurableInfrastructure baseDurable;
        private final RedisClientConfig clientConfig;
        private final RedisConnectionProvider connectionProvider;
        private String keyPrefix = RedisKeySchema.DEFAULT_PREFIX;
        private RedisOverlayMetrics metrics;
        private boolean controlPlaneNudgeEnabled = true;
        private Duration controlPlaneCheckInterval = RedisAcceleratedRunControlPlane.DEFAULT_CHECK_INTERVAL;
        private Duration controlPlaneFallbackPollInterval = RedisAcceleratedRunControlPlane.DEFAULT_FALLBACK_POLL_INTERVAL;
        private boolean turnWakeupEnabled = true;
        private boolean scheduleNotifyEnabled = true;
        private Duration wakeupWorkCoalesceWindow = RedisTurnWakeupChannel.DEFAULT_WORK_COALESCE_WINDOW;
        private Duration eventStreamCheckInterval = Duration.ofSeconds(5);
        private Duration eventStreamFallbackPollInterval = Duration.ofMillis(500);
        private TenantLimits quotaLimits;
        private Function<String, TenantLimits> quotaLimitsResolver;
        private boolean countSubagentsTowardConcurrency;
        private StepRateLimitBehavior stepRateLimitBehavior = StepRateLimitBehavior.DENY;
        private RedisTenantQuotaPolicy.FailureMode quotaFailureMode = RedisTenantQuotaPolicy.FailureMode.FAIL_CLOSED;
        private Duration quotaLeaseTtl = RedisTenantQuotaPolicy.DEFAULT_LEASE_TTL;
        private ZoneId quotaResetZone = ZoneOffset.UTC;

        private Builder(
                RuntimeInfrastructure baseRuntime,
                DurableInfrastructure baseDurable,
                RedisClientConfig clientConfig,
                RedisConnectionProvider connectionProvider
        ) {
            this.baseRuntime = baseRuntime;
            this.baseDurable = baseDurable;
            this.clientConfig = clientConfig;
            this.connectionProvider = connectionProvider;
        }

        public Builder keyPrefix(String keyPrefix) {
            this.keyPrefix = RedisKeySchema.validatePrefix(keyPrefix);
            return this;
        }

        public Builder metrics(RedisOverlayMetrics metrics) {
            this.metrics = metrics;
            return this;
        }

        public Builder controlPlaneNudgeEnabled(boolean enabled) {
            this.controlPlaneNudgeEnabled = enabled;
            return this;
        }

        public Builder controlPlaneCheckInterval(Duration interval) {
            this.controlPlaneCheckInterval = Objects.requireNonNull(interval, "interval");
            return this;
        }

        public Builder controlPlaneFallbackPollInterval(Duration interval) {
            this.controlPlaneFallbackPollInterval = Objects.requireNonNull(interval, "interval");
            return this;
        }

        public Builder turnWakeupEnabled(boolean enabled) {
            this.turnWakeupEnabled = enabled;
            return this;
        }

        public Builder scheduleNotifyEnabled(boolean enabled) {
            this.scheduleNotifyEnabled = enabled;
            return this;
        }

        public Builder wakeupWorkCoalesceWindow(Duration window) {
            this.wakeupWorkCoalesceWindow = Objects.requireNonNull(window, "window");
            return this;
        }

        public Builder eventStreamCheckInterval(Duration interval) {
            this.eventStreamCheckInterval = Objects.requireNonNull(interval, "interval");
            return this;
        }

        public Builder eventStreamFallbackPollInterval(Duration interval) {
            this.eventStreamFallbackPollInterval = Objects.requireNonNull(interval, "interval");
            return this;
        }

        public Builder quotaLimits(TenantLimits limits) {
            this.quotaLimits = limits;
            return this;
        }

        public Builder quotaLimitsResolver(Function<String, TenantLimits> resolver) {
            this.quotaLimitsResolver = resolver;
            return this;
        }

        public Builder countSubagentsTowardConcurrency(boolean value) {
            this.countSubagentsTowardConcurrency = value;
            return this;
        }

        public Builder stepRateLimitBehavior(StepRateLimitBehavior behavior) {
            this.stepRateLimitBehavior = Objects.requireNonNull(behavior, "behavior");
            return this;
        }

        public Builder quotaFailureMode(RedisTenantQuotaPolicy.FailureMode mode) {
            this.quotaFailureMode = Objects.requireNonNull(mode, "mode");
            return this;
        }

        public Builder quotaLeaseTtl(Duration ttl) {
            this.quotaLeaseTtl = Objects.requireNonNull(ttl, "ttl");
            return this;
        }

        public Builder quotaResetZone(ZoneId zone) {
            this.quotaResetZone = Objects.requireNonNull(zone, "zone");
            return this;
        }

        public RedisClusterOverlay build() {
            return new RedisClusterOverlay(this);
        }
    }
}
