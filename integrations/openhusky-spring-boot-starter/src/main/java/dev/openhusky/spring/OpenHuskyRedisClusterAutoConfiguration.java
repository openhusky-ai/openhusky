package dev.openhusky.spring;

import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.cluster.jdbc.JdbcApprovalStore;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.redis.RedisAcceleratedRunControlPlane;
import dev.openhusky.cluster.redis.RedisClientConfig;
import dev.openhusky.cluster.redis.RedisConnectionProvider;
import dev.openhusky.cluster.redis.RedisKeySchema;
import dev.openhusky.cluster.redis.RedisOverlayMetrics;
import dev.openhusky.cluster.redis.RedisPubSubHub;
import dev.openhusky.cluster.redis.RedisScheduleWakeupChannel;
import dev.openhusky.cluster.redis.RedisTenantQuotaPolicy;
import dev.openhusky.cluster.redis.RedisTurnWakeupChannel;
import dev.openhusky.cluster.redis.agui.RedisEventStreamLog;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.quota.InMemoryTenantQuotaPolicy;
import dev.openhusky.core.quota.QuotaPolicy;
import dev.openhusky.core.schedule.ScheduleWakeupChannel;
import dev.openhusky.session.jdbc.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AllNestedConditions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.ClassUtils;
import redis.clients.jedis.JedisPool;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Optional Spring Boot auto-configuration wiring the Redis hybrid cluster overlay
 * ({@code openhusky.cluster.redis.enabled=true}, disabled by default — RFC-031 §4.2).
 *
 * <p>Validation runs whenever {@code openhusky.cluster.redis.enabled=true} even if optional
 * classes are absent so misconfigurations fail fast with actionable property errors instead of
 * silently degrading.</p>
 */
@AutoConfiguration(
        afterName = "org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration",
        after = OpenHuskyJdbcSessionAutoConfiguration.class,
        before = {
                OpenHuskyClusterAutoConfiguration.class,
                OpenHuskyAutoConfiguration.class,
                OpenHuskyDurableAutoConfiguration.class,
                OpenHuskyAgUiAutoConfiguration.class
        }
)
@Conditional(OpenHuskyRedisClusterAutoConfiguration.RedisEnabledCondition.class)
@EnableConfigurationProperties(OpenHuskyProperties.class)
public class OpenHuskyRedisClusterAutoConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(OpenHuskyRedisClusterAutoConfiguration.class);
    private static final String REDIS_OVERLAY_CLASS = "dev.openhusky.cluster.redis.RedisClusterOverlay";
    private static final String JEDIS_CLASS = "redis.clients.jedis.Jedis";
    private static final String JDBC_CLUSTER_CLASS = "dev.openhusky.cluster.jdbc.JdbcRunControlPlane";
    private static final String AGUI_EVENT_LOG_CLASS = "dev.openhusky.agui.EventStreamLog";
    private static final String REDIS_EVENT_LOG_CLASS = "dev.openhusky.cluster.redis.agui.RedisEventStreamLog";
    private static final String SQL_DIALECT_HINT =
            "Mark the intended SqlDialect bean @Primary or remove the duplicate SqlDialect bean.";

    /**
     * Unconditional validator triggered whenever {@code openhusky.cluster.redis.enabled=true}.
     */
    @Bean
    RedisOverlayValidator openHuskyRedisOverlayValidator(
            OpenHuskyProperties properties,
            ObjectProvider<DataSource> dataSourceProvider
    ) {
        validateConfiguration(properties, dataSourceProvider);
        return new RedisOverlayValidator();
    }

    static final class RedisOverlayValidator {}

    private static void validateConfiguration(
            OpenHuskyProperties properties,
            ObjectProvider<DataSource> dataSourceProvider
    ) {
        OpenHuskyProperties.Cluster cluster = properties.getCluster();
        OpenHuskyProperties.Cluster.Redis redis = cluster.getRedis();
        ClassLoader cl = OpenHuskyRedisClusterAutoConfiguration.class.getClassLoader();

        if (cluster.getMode() != OpenHuskyProperties.Cluster.Mode.JDBC) {
            throw new IllegalStateException(
                    "openhusky.cluster.redis.enabled=true requires openhusky.cluster.mode=jdbc (got "
                            + cluster.getMode() + ")");
        }
        try {
            DataSource ds = dataSourceProvider.getIfUnique();
            if (ds == null) {
                throw new IllegalStateException(
                        "openhusky.cluster.redis.enabled=true requires a single unique DataSource bean");
            }
        } catch (IllegalStateException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new IllegalStateException(
                    "openhusky.cluster.redis.enabled=true requires a single unique DataSource bean", ex);
        }

        if (!ClassUtils.isPresent(REDIS_OVERLAY_CLASS, cl)) {
            throw new IllegalStateException(
                    "openhusky.cluster.redis.enabled=true requires dev.openhusky:openhusky-cluster-redis on the classpath");
        }
        if (!ClassUtils.isPresent(JEDIS_CLASS, cl)) {
            throw new IllegalStateException(
                    "openhusky.cluster.redis.enabled=true requires redis.clients:jedis:5.2.x on the classpath");
        }
        if (!ClassUtils.isPresent(JDBC_CLUSTER_CLASS, cl)) {
            throw new IllegalStateException(
                    "openhusky.cluster.redis.enabled=true requires dev.openhusky:openhusky-cluster-jdbc on the classpath");
        }
        if (redis.isEventStreamEnabled()
                && ClassUtils.isPresent(AGUI_EVENT_LOG_CLASS, cl)
                && !ClassUtils.isPresent(REDIS_EVENT_LOG_CLASS, cl)) {
            throw new IllegalStateException(
                    "openhusky.cluster.redis.event-stream-enabled=true requires RedisEventStreamLog on the classpath");
        }

        String prefix = redis.getKeyPrefix();
        if (prefix != null && (prefix.indexOf('{') >= 0 || prefix.indexOf('}') >= 0)) {
            throw new IllegalStateException(
                    "openhusky.cluster.redis.key-prefix must not contain '{' or '}'");
        }

        requirePositive(redis.getConnectTimeout(), "openhusky.cluster.redis.connect-timeout");
        requirePositive(redis.getSocketTimeout(), "openhusky.cluster.redis.socket-timeout");
        requirePositive(redis.getPoolWaitTimeout(), "openhusky.cluster.redis.pool-wait-timeout");
        requirePositive(redis.getEventStreamRetentionTtl(), "openhusky.cluster.redis.event-stream-retention-ttl");
        requirePositive(redis.getStaleStreamAge(), "openhusky.cluster.redis.stale-stream-age");
        requirePositive(redis.getStaleStreamScanInterval(), "openhusky.cluster.redis.stale-stream-scan-interval");
        requirePositive(redis.getEventStreamCheckInterval(), "openhusky.cluster.redis.event-stream-check-interval");
        requirePositive(redis.getEventStreamFallbackPollInterval(), "openhusky.cluster.redis.event-stream-fallback-poll-interval");
        requirePositive(redis.getControlPlaneCheckInterval(), "openhusky.cluster.redis.control-plane-check-interval");
        requirePositive(redis.getControlPlaneFallbackPollInterval(), "openhusky.cluster.redis.control-plane-fallback-poll-interval");
        if (redis.getEventStreamMaxEventsPerRun() <= 0) {
            throw new IllegalStateException("openhusky.cluster.redis.event-stream-max-events-per-run must be positive");
        }
        if (redis.getMaxPoolSize() <= 0 || redis.getMaxIdle() < 0) {
            throw new IllegalStateException("openhusky.cluster.redis max-pool-size must be > 0 and max-idle >= 0");
        }

        OpenHuskyProperties.Cluster.Redis.Quota q = redis.getQuota();
        if (q.isEnabled()) {
            Duration leaseTtl = q.getLeaseTtl();
            requirePositive(leaseTtl, "openhusky.cluster.redis.quota.lease-ttl");
            long budgetMs = redis.getConnectTimeout().toMillis()
                    + redis.getSocketTimeout().toMillis()
                    + redis.getPoolWaitTimeout().toMillis();
            long renewMarginMs = leaseTtl.toMillis() / 3L;
            if (budgetMs >= renewMarginMs) {
                throw new IllegalStateException(
                        "openhusky.cluster.redis timeout budget (" + budgetMs
                                + "ms) must be strictly less than quota.lease-ttl / 3 (" + renewMarginMs + "ms)");
            }
            if (q.getMaxConcurrentRuns() <= 0
                    && q.getMaxConcurrentSubagentRuns() <= 0
                    && q.getRequestsPerMinute() <= 0
                    && q.getTokensPerMinute() <= 0L
                    && q.getMaxDailyCostUsd() <= 0.0) {
                throw new IllegalStateException(
                        "openhusky.cluster.redis.quota.enabled=true requires at least one positive quota limit");
            }
            String zone = q.getResetZone();
            if (zone == null || zone.isBlank()) {
                throw new IllegalStateException("openhusky.cluster.redis.quota.reset-zone must not be blank");
            }
            ZoneId.of(zone.trim());
        }
    }

    private static void requirePositive(Duration d, String name) {
        if (d == null || d.isZero() || d.isNegative()) {
            throw new IllegalStateException(name + " must be a positive duration");
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({RedisConnectionProvider.class, RedisPubSubHub.class, JdbcRunControlPlane.class})
    static class RedisOverlayWiringConfiguration {

        @Bean
        @ConditionalOnMissingBean(RedisOverlayMetrics.class)
        public RedisOverlayMetrics openHuskyRedisOverlayMetrics() {
            return new RedisOverlayMetrics();
        }

        @Bean
        @ConditionalOnMissingBean(RedisKeySchema.class)
        public RedisKeySchema openHuskyRedisKeySchema(
                RedisOverlayValidator validator,
                OpenHuskyProperties properties
        ) {
            return new RedisKeySchema(properties.getCluster().getRedis().getKeyPrefix());
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(RedisConnectionProvider.class)
        public RedisConnectionProvider openHuskyRedisConnectionProvider(
                RedisOverlayValidator validator,
                OpenHuskyProperties properties,
                ObjectProvider<JedisPool> jedisPoolProvider
        ) {
            OpenHuskyProperties.Cluster.Redis r = properties.getCluster().getRedis();
            RedisClientConfig config = toClientConfig(r);

            JedisPool borrowed = SpringBeanResolution.resolveOptionalUnique(
                    jedisPoolProvider, JedisPool.class,
                    "Mark one JedisPool bean @Primary or provide a RedisConnectionProvider bean.");
            if (borrowed != null) {
                if (r.getMode() != OpenHuskyProperties.Cluster.Redis.Mode.STANDALONE) {
                    throw new IllegalStateException(
                            "A borrowed JedisPool bean is only supported when openhusky.cluster.redis.mode=standalone");
                }
                LOG.info("OpenHusky Redis overlay using borrowed JedisPool with matching subscriber config (mode={})",
                        r.getMode());
                return RedisConnectionProvider.fromBorrowedPool(borrowed, config);
            }

            LOG.info("OpenHusky Redis overlay creating owned connection provider (mode={}, target={}, prefix={})",
                    r.getMode(),
                    r.getMode() == OpenHuskyProperties.Cluster.Redis.Mode.STANDALONE
                            ? RedisClientConfig.redactUri(config.uri())
                            : r.getNodes().stream().map(RedisClientConfig::redactNode).toList(),
                    RedisKeySchema.validatePrefix(r.getKeyPrefix()));
            return RedisConnectionProvider.create(config);
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(RedisPubSubHub.class)
        public RedisPubSubHub openHuskyRedisPubSubHub(
                RedisConnectionProvider provider,
                RedisOverlayMetrics metrics
        ) {
            return new RedisPubSubHub(provider, metrics);
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(TurnWakeupChannel.class)
        @ConditionalOnProperty(
                prefix = "openhusky.cluster.redis",
                name = "turn-wakeup-enabled",
                havingValue = "true",
                matchIfMissing = true)
        public RedisTurnWakeupChannel openHuskyRedisTurnWakeupChannel(
                RedisConnectionProvider provider,
                RedisPubSubHub pubSubHub,
                RedisKeySchema keySchema,
                RedisOverlayMetrics metrics
        ) {
            LOG.info("OpenHusky Redis overlay enabled path: TurnWakeupChannel=redis");
            return new RedisTurnWakeupChannel(provider, pubSubHub, keySchema, metrics);
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(ScheduleWakeupChannel.class)
        @ConditionalOnProperty(
                prefix = "openhusky.wakeup",
                name = "schedule-notify-enabled",
                havingValue = "true",
                matchIfMissing = true)
        public RedisScheduleWakeupChannel openHuskyRedisScheduleWakeupChannel(
                RedisConnectionProvider provider,
                RedisPubSubHub pubSubHub,
                RedisKeySchema keySchema,
                RedisOverlayMetrics metrics
        ) {
            return new RedisScheduleWakeupChannel(provider, pubSubHub, keySchema, metrics);
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(RunControlPlane.class)
        @ConditionalOnProperty(
                prefix = "openhusky.cluster.redis",
                name = "control-plane-nudge-enabled",
                havingValue = "true",
                matchIfMissing = true)
        public RedisAcceleratedRunControlPlane openHuskyRedisRunControlPlane(
                DataSource dataSource,
                OpenHuskyProperties properties,
                RedisConnectionProvider provider,
                RedisPubSubHub pubSubHub,
                RedisKeySchema keySchema,
                RedisOverlayMetrics metrics,
                ObjectProvider<SqlDialect> sqlDialectProvider,
                ObjectProvider<JdbcApprovalStore> approvalStoreProvider
        ) {
            OpenHuskyProperties.Cluster cluster = properties.getCluster();
            OpenHuskyProperties.Cluster.Redis redis = cluster.getRedis();
            JdbcRunControlPlane.Builder delegateBuilder = JdbcRunControlPlane.builder(dataSource)
                    .schemaAutoInit(cluster.isSchemaAutoInit());
            if (cluster.getTablePrefix() != null && !cluster.getTablePrefix().isBlank()) {
                delegateBuilder.tablePrefix(cluster.getTablePrefix());
            }
            if (cluster.getControlPollInterval() != null) {
                delegateBuilder.pollInterval(cluster.getControlPollInterval());
            }
            // Only wire PG NOTIFY into delegate when Redis turn wakeup is disabled and PG channel is configured.
            boolean usePgInDelegate = !redis.isTurnWakeupEnabled()
                    && cluster.getPgNotifyChannel() != null
                    && !cluster.getPgNotifyChannel().isBlank();
            if (usePgInDelegate) {
                delegateBuilder.pgNotifyChannel(cluster.getPgNotifyChannel().trim());
                delegateBuilder.pgListenConnectionSupplier(() -> openPgListenConnection(dataSource));
                if (cluster.getPgFallbackPollInterval() != null) {
                    delegateBuilder.pgFallbackPollInterval(cluster.getPgFallbackPollInterval());
                }
            }
            SqlDialect dialect = SpringBeanResolution.resolveOptionalUnique(
                    sqlDialectProvider, SqlDialect.class, SQL_DIALECT_HINT);
            if (dialect != null) {
                delegateBuilder.dialect(dialect);
            }
            JdbcApprovalStore approvalStore = approvalStoreProvider.getIfUnique();
            if (approvalStore != null) {
                delegateBuilder.approvalStore(approvalStore);
            }
            JdbcRunControlPlane delegate = delegateBuilder.build();
            LOG.info("OpenHusky Redis overlay enabled path: RunControlPlane=redis+jdbc (pgNotifyInDelegate={})",
                    usePgInDelegate);
            return new RedisAcceleratedRunControlPlane(
                    delegate,
                    provider,
                    pubSubHub,
                    keySchema,
                    metrics,
                    redis.getControlPlaneCheckInterval(),
                    redis.getControlPlaneFallbackPollInterval(),
                    true
            );
        }

        /**
         * When Redis handles RunControlPlane nudges, Redis TurnWakeupChannel is DISABLED, and PG NOTIFY
         * is configured, explicitly exposes the wrapped JDBC delegate's TurnWakeupChannel bean.
         */
        @Bean
        @ConditionalOnMissingBean(TurnWakeupChannel.class)
        @Conditional(RedisWakeupDisabledWithPgCondition.class)
        public TurnWakeupChannel openHuskyRedisFallbackPgWakeupChannel(RunControlPlane controlPlane) {
            if (controlPlane instanceof RedisAcceleratedRunControlPlane acc
                    && acc.delegate() instanceof JdbcRunControlPlane jdbc) {
                return jdbc.turnWakeupChannel().orElseGet(TurnWakeupChannel::noop);
            }
            return TurnWakeupChannel.noop();
        }

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(QuotaPolicy.class)
        @ConditionalOnProperty(prefix = "openhusky.cluster.redis.quota", name = "enabled", havingValue = "true")
        public RedisTenantQuotaPolicy openHuskyRedisQuotaPolicy(
                RedisConnectionProvider provider,
                RedisKeySchema keySchema,
                RedisOverlayMetrics metrics,
                OpenHuskyProperties properties
        ) {
            OpenHuskyProperties.Cluster.Redis.Quota q = properties.getCluster().getRedis().getQuota();
            InMemoryTenantQuotaPolicy.TenantLimits limits = InMemoryTenantQuotaPolicy.TenantLimits.builder()
                    .maxConcurrentRuns(q.getMaxConcurrentRuns())
                    .maxConcurrentSubagentRuns(q.getMaxConcurrentSubagentRuns())
                    .requestsPerMinute(q.getRequestsPerMinute())
                    .tokensPerMinute(q.getTokensPerMinute())
                    .maxDailyCostUsd(q.getMaxDailyCostUsd())
                    .build();
            RedisTenantQuotaPolicy.FailureMode fm = switch (q.getFailureMode()) {
                case FAIL_CLOSED -> RedisTenantQuotaPolicy.FailureMode.FAIL_CLOSED;
                case FAIL_OPEN -> RedisTenantQuotaPolicy.FailureMode.FAIL_OPEN;
            };
            InMemoryTenantQuotaPolicy.StepRateLimitBehavior srb = switch (q.getStepRateLimitBehavior()) {
                case DENY -> InMemoryTenantQuotaPolicy.StepRateLimitBehavior.DENY;
                case THROTTLE -> InMemoryTenantQuotaPolicy.StepRateLimitBehavior.THROTTLE;
            };
            LOG.info("OpenHusky Redis overlay enabled path: QuotaPolicy=redis (failureMode={}, leaseTtl={})",
                    fm, q.getLeaseTtl());
            return RedisTenantQuotaPolicy.builder(provider)
                    .keySchema(keySchema)
                    .metrics(metrics)
                    .defaultLimits(limits)
                    .countSubagentsTowardConcurrency(q.isCountSubagentsTowardConcurrency())
                    .stepRateLimitBehavior(srb)
                    .failureMode(fm)
                    .leaseTtl(q.getLeaseTtl())
                    .resetZone(ZoneId.of(q.getResetZone().trim()))
                    .build();
        }

        private static RedisClientConfig toClientConfig(OpenHuskyProperties.Cluster.Redis r) {
            RedisClientConfig.Mode mode = switch (r.getMode()) {
                case STANDALONE -> RedisClientConfig.Mode.STANDALONE;
                case SENTINEL -> RedisClientConfig.Mode.SENTINEL;
                case CLUSTER -> RedisClientConfig.Mode.CLUSTER;
            };
            return RedisClientConfig.builder()
                    .mode(mode)
                    .uri(r.getUri())
                    .nodes(r.getNodes())
                    .sentinelMaster(r.getSentinelMaster())
                    .username(r.getUsername())
                    .password(r.getPassword())
                    .sentinelUsername(r.getSentinelUsername())
                    .sentinelPassword(r.getSentinelPassword())
                    .ssl(r.isSsl())
                    .connectTimeout(r.getConnectTimeout())
                    .socketTimeout(r.getSocketTimeout())
                    .poolWaitTimeout(r.getPoolWaitTimeout())
                    .maxPoolSize(r.getMaxPoolSize())
                    .maxIdle(r.getMaxIdle())
                    .build();
        }

        private static Connection openPgListenConnection(DataSource dataSource) {
            try {
                return dataSource.getConnection();
            } catch (SQLException ex) {
                throw new IllegalStateException("Failed to open PostgreSQL LISTEN connection", ex);
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass({EventStreamLog.class, RedisEventStreamLog.class})
    @ConditionalOnProperty(
            prefix = "openhusky.cluster.redis",
            name = "event-stream-enabled",
            havingValue = "true",
            matchIfMissing = true)
    static class RedisEventStreamConfiguration {

        @Bean(destroyMethod = "close")
        @ConditionalOnMissingBean(EventStreamLog.class)
        public RedisEventStreamLog openHuskyRedisEventStreamLog(
                RedisConnectionProvider provider,
                RedisPubSubHub pubSubHub,
                RedisKeySchema keySchema,
                RedisOverlayMetrics metrics,
                ObjectProvider<TurnStore> turnStoreProvider,
                ObjectProvider<SessionLeaseManager> leaseManagerProvider,
                OpenHuskyProperties properties
        ) {
            OpenHuskyProperties.Cluster.Redis r = properties.getCluster().getRedis();
            LOG.info("OpenHusky Redis overlay enabled path: EventStreamLog=redis (maxEvents={}, retention={}, staleAge={})",
                    r.getEventStreamMaxEventsPerRun(), r.getEventStreamRetentionTtl(), r.getStaleStreamAge());
            return RedisEventStreamLog.builder(provider, pubSubHub)
                    .keySchema(keySchema)
                    .metrics(metrics)
                    .turnStoreSupplier(() -> turnStoreProvider.getIfUnique())
                    .leaseManagerSupplier(() -> leaseManagerProvider.getIfUnique())
                    .maxEventsPerRun(r.getEventStreamMaxEventsPerRun())
                    .retentionTtl(r.getEventStreamRetentionTtl())
                    .staleStreamAge(r.getStaleStreamAge())
                    .staleStreamScanInterval(r.getStaleStreamScanInterval())
                    .checkInterval(r.getEventStreamCheckInterval())
                    .fallbackPollInterval(r.getEventStreamFallbackPollInterval())
                    .autoStartReaper(false)
                    .build();
        }

        @Bean
        @ConditionalOnBean(RedisEventStreamLog.class)
        public SmartLifecycle openHuskyRedisStreamReaperLifecycle(RedisEventStreamLog log) {
            return new SmartLifecycle() {
                private final AtomicBoolean running = new AtomicBoolean(false);

                @Override
                public void start() {
                    if (running.compareAndSet(false, true)) {
                        log.startReaper();
                    }
                }

                @Override
                public void stop() {
                    running.set(false);
                }

                @Override
                public boolean isRunning() {
                    return running.get();
                }

                @Override
                public boolean isAutoStartup() {
                    return true;
                }

                @Override
                public int getPhase() {
                    return SmartLifecycle.DEFAULT_PHASE - 50;
                }
            };
        }
    }

    static final class RedisEnabledCondition extends AllNestedConditions {
        RedisEnabledCondition() {
            super(ConfigurationPhase.PARSE_CONFIGURATION);
        }

        @ConditionalOnProperty(prefix = "openhusky", name = "enabled", havingValue = "true", matchIfMissing = true)
        static class OpenHuskyEnabled {}

        @ConditionalOnProperty(prefix = "openhusky.cluster.redis", name = "enabled", havingValue = "true")
        static class RedisEnabled {}
    }

    static final class RedisWakeupDisabledWithPgCondition extends AllNestedConditions {
        RedisWakeupDisabledWithPgCondition() {
            super(ConfigurationPhase.REGISTER_BEAN);
        }

        @ConditionalOnProperty(prefix = "openhusky.cluster.redis", name = "turn-wakeup-enabled", havingValue = "false")
        static class RedisWakeupDisabled {}

        @ConditionalOnProperty(prefix = "openhusky.cluster", name = "pg-notify-channel")
        static class PgNotifyConfigured {}
    }
}
