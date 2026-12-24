package dev.openhusky.spring;

import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.cluster.redis.RedisAcceleratedRunControlPlane;
import dev.openhusky.cluster.redis.RedisConnectionProvider;
import dev.openhusky.cluster.redis.RedisPubSubHub;
import dev.openhusky.cluster.redis.RedisTenantQuotaPolicy;
import dev.openhusky.cluster.redis.RedisTurnWakeupChannel;
import dev.openhusky.cluster.redis.agui.RedisEventStreamLog;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.quota.QuotaPolicy;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import redis.clients.jedis.JedisPool;

import javax.sql.DataSource;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyRedisClusterAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyJdbcSessionAutoConfiguration.class,
                    OpenHuskyRedisClusterAutoConfiguration.class,
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyDurableAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class
            ))
            .withUserConfiguration(H2DataSourceConfig.class);

    @Test
    void suppliedProviderNeedsNoDuplicateUri() {
        var config = dev.openhusky.cluster.redis.RedisClientConfig.uri("redis://127.0.0.1:6399");
        contextRunner.withBean(RedisConnectionProvider.class, () -> RedisConnectionProvider.create(config))
                .withPropertyValues("openhusky.cluster.mode=jdbc", "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.redis.enabled=true")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(RedisConnectionProvider.class);
                    assertThat(ctx.getBean(RedisConnectionProvider.class).config()).isSameAs(config);
                });
    }

    @Test
    void disabledByDefaultPreservesPureJdbcDefaults() {
        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.durable.enabled=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(RedisConnectionProvider.class);
                    assertThat(ctx).doesNotHaveBean(RedisPubSubHub.class);
                    assertThat(ctx.getBean(RunControlPlane.class)).isInstanceOf(JdbcRunControlPlane.class);
                    assertThat(ctx.getBean(EventStreamLog.class)).isInstanceOf(JdbcEventStreamLog.class);
                });
    }

    @Test
    void enabledRequiresJdbcModeAndValidTopologyAndQuotaLimits() {
        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=in-memory",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6379"
                )
                .run(ctx -> assertThat(ctx).hasFailed()
                        .getFailure().hasMessageContaining("openhusky.cluster.mode=jdbc"));

        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6379",
                        "openhusky.cluster.redis.key-prefix=bad{tag}:"
                )
                .run(ctx -> assertThat(ctx).hasFailed()
                        .getFailure().hasMessageContaining("key-prefix"));

        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6379",
                        "openhusky.cluster.redis.quota.enabled=true"
                )
                .run(ctx -> assertThat(ctx).hasFailed()
                        .getFailure().hasMessageContaining("at least one positive quota limit"));

        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6379",
                        "openhusky.cluster.redis.quota.enabled=true",
                        "openhusky.cluster.redis.quota.max-concurrent-runs=10",
                        "openhusky.cluster.redis.quota.lease-ttl=5s"
                )
                .run(ctx -> assertThat(ctx).hasFailed()
                        .getFailure().hasMessageContaining("timeout budget"));
    }

    @Test
    void enabledWiresAllFourRedisPathsAndBacksOffJdbcEventStreamLog() {
        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.durable.enabled=true",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6399",
                        "openhusky.cluster.redis.key-prefix=test-redis:",
                        "openhusky.cluster.redis.quota.enabled=true",
                        "openhusky.cluster.redis.quota.max-concurrent-runs=25"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(RedisConnectionProvider.class);
                    assertThat(ctx).hasSingleBean(RedisPubSubHub.class);
                    assertThat(ctx.getBean(EventStreamLog.class)).isInstanceOf(RedisEventStreamLog.class);
                    assertThat(ctx.getBean(TurnWakeupChannel.class)).isInstanceOf(RedisTurnWakeupChannel.class);
                    assertThat(ctx.getBean(RunControlPlane.class)).isInstanceOf(RedisAcceleratedRunControlPlane.class);
                    assertThat(ctx.getBean(QuotaPolicy.class)).isInstanceOf(RedisTenantQuotaPolicy.class);
                    assertThat(ctx).doesNotHaveBean(JdbcEventStreamLog.class);
                });
    }

    @Test
    void borrowedStandaloneJedisPoolIsNotClosedOnContextClose() {
        JedisPool externalPool = new JedisPool("127.0.0.1", 6399);
        try {
            contextRunner
                    .withBean("externalJedisPool", JedisPool.class, () -> externalPool,
                            bd -> bd.setDestroyMethodName(""))
                    .withPropertyValues(
                            "openhusky.cluster.mode=jdbc",
                            "openhusky.cluster.schema-auto-init=true",
                            "openhusky.cluster.redis.enabled=true",
                            "openhusky.cluster.redis.uri=redis://127.0.0.1:6399"
                    )
                    .run(ctx -> {
                        assertThat(ctx).hasNotFailed();
                        assertThat(ctx.getBean(RedisConnectionProvider.class).ownsCommandClient()).isFalse();
                    });
            assertThat(externalPool.isClosed()).isFalse();
        } finally {
            externalPool.close();
        }
    }

    @Test
    void userBeansOverrideRedisDefaultsAndDisabledWakeupExposesPgChannel() {
        contextRunner
                .withUserConfiguration(UserOverridesConfig.class)
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6399",
                        "openhusky.cluster.redis.turn-wakeup-enabled=false",
                        "openhusky.cluster.pg-notify-channel=husky_wakeup"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(EventStreamLog.class)).isSameAs(UserOverridesConfig.CUSTOM_LOG);
                    assertThat(ctx.getBean(TurnWakeupChannel.class)).isNotInstanceOf(RedisTurnWakeupChannel.class);
                    assertThat(ctx.getBean(RunControlPlane.class)).isInstanceOf(RedisAcceleratedRunControlPlane.class);
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class H2DataSourceConfig {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:redis_starter_" + UUID.randomUUID().toString().replace("-", "")
                    + ";DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class UserOverridesConfig {
        static final EventStreamLog CUSTOM_LOG = new dev.openhusky.agui.InMemoryEventStreamLog();

        @Bean
        EventStreamLog customEventStreamLog() {
            return CUSTOM_LOG;
        }
    }
}
