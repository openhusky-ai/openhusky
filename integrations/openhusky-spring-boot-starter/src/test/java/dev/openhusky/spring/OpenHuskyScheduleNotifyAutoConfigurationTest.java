package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.cluster.jdbc.JdbcScheduleStore;
import dev.openhusky.cluster.redis.RedisScheduleWakeupChannel;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.schedule.ScheduleWakeupChannel;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyScheduleNotifyAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyJdbcSessionAutoConfiguration.class,
                    OpenHuskyRedisClusterAutoConfiguration.class,
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyDurableAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class
            ))
            .withUserConfiguration(BaseConfig.class);

    @Test
    void priorityHostBeatsRedisAndRedisBeatsPgAndPgBeatsNone() {
        ScheduleWakeupChannel hostChannel = new ScheduleWakeupChannel() {
            @Override public boolean isHealthy() { return true; }
        };

        // 1. Host channel beats both Redis and PG
        contextRunner
                .withBean("hostScheduleWakeup", ScheduleWakeupChannel.class, () -> hostChannel)
                .withPropertyValues(
                        "spring.main.allow-circular-references=false",
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.pg-notify-channel=oh_pg_sched",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6399",
                        "openhusky.wakeup.enabled=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    ScheduleDispatcher dispatcher = ctx.getBean(ScheduleDispatcher.class);
                    ScheduleStore store = ctx.getBean(ScheduleStore.class);
                    assertThat(dispatcher.wakeupChannel()).isSameAs(hostChannel);
                    assertThat(store.wakeupChannel()).contains(hostChannel);
                    assertThat(dispatcher.notifiedMaxPollInterval()).isEqualTo(Duration.ofSeconds(60));
                });

        // 2. Enabled Redis beats configured PG
        contextRunner
                .withPropertyValues(
                        "spring.main.allow-circular-references=false",
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.pg-notify-channel=oh_pg_sched",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6399",
                        "openhusky.wakeup.enabled=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(ScheduleWakeupChannel.class);
                    ScheduleWakeupChannel ch = ctx.getBean(ScheduleWakeupChannel.class);
                    assertThat(ch).isInstanceOf(RedisScheduleWakeupChannel.class);
                    assertThat(ctx.getBean(ScheduleStore.class).wakeupChannel()).contains(ch);
                    assertThat(ctx.getBean(ScheduleDispatcher.class).wakeupChannel()).isSameAs(ch);
                });

        // 3. Pure JDBC with PG notify channel exposes PG schedule channel
        contextRunner
                .withPropertyValues(
                        "spring.main.allow-circular-references=false",
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.pg-notify-channel=oh_pg_sched",
                        "openhusky.wakeup.enabled=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(ScheduleWakeupChannel.class);
                    ScheduleWakeupChannel ch = ctx.getBean(ScheduleWakeupChannel.class);
                    assertThat(ctx.getBean(ScheduleStore.class).wakeupChannel()).contains(ch);
                    assertThat(ctx.getBean(ScheduleDispatcher.class).wakeupChannel()).isSameAs(ch);
                });

        // 4. Pure JDBC without PG keeps noop
        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.wakeup.enabled=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(ScheduleWakeupChannel.class);
                    assertThat(ctx.getBean(ScheduleStore.class).wakeupChannel()).isEmpty();
                    assertThat(ctx.getBean(ScheduleDispatcher.class).wakeupChannel())
                            .isSameAs(ScheduleWakeupChannel.noop());
                });
    }

    @Test
    void writerOnlyNodeWiresChannelIntoStoreWithoutStartingDispatcher() {
        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6399",
                        "openhusky.wakeup.enabled=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(ScheduleDispatcher.class);
                    ScheduleStore store = ctx.getBean(ScheduleStore.class);
                    assertThat(store).isInstanceOf(JdbcScheduleStore.class);
                    assertThat(store.wakeupChannel()).isPresent();
                    assertThat(store.wakeupChannel().get()).isInstanceOf(RedisScheduleWakeupChannel.class);
                });
    }

    @Test
    void explicitDisableAndNotifiedMaxPollIntervalValidationAndRedisAbsentReflection() {
        ScheduleWakeupChannel hostChannel = new ScheduleWakeupChannel() {};

        contextRunner
                .withBean("hostScheduleWakeup", ScheduleWakeupChannel.class, () -> hostChannel)
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.pg-notify-channel=oh_pg_sched",
                        "openhusky.cluster.redis.enabled=true",
                        "openhusky.cluster.redis.uri=redis://127.0.0.1:6399",
                        "openhusky.wakeup.enabled=true",
                        "openhusky.wakeup.schedule-notify-enabled=false"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).doesNotHaveBean(RedisScheduleWakeupChannel.class);
                    assertThat(ctx.getBean(ScheduleStore.class).wakeupChannel()).isEmpty();
                    ScheduleDispatcher dispatcher = ctx.getBean(ScheduleDispatcher.class);
                    assertThat(dispatcher.scheduleNotifyEnabled()).isFalse();
                    assertThat(dispatcher.wakeupChannel()).isSameAs(ScheduleWakeupChannel.noop());
                });

        // Default notified max poll interval takes max(60s, schedule-max-poll-interval)
        contextRunner
                .withPropertyValues(
                        "openhusky.wakeup.enabled=true",
                        "openhusky.wakeup.schedule-max-poll-interval=90s"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx.getBean(ScheduleDispatcher.class).notifiedMaxPollInterval())
                            .isEqualTo(Duration.ofSeconds(90));
                });

        // Explicit notified max poll interval < max poll interval fails fast when enabled
        contextRunner
                .withPropertyValues(
                        "openhusky.wakeup.enabled=true",
                        "openhusky.wakeup.schedule-max-poll-interval=10s",
                        "openhusky.wakeup.schedule-notified-max-poll-interval=5s"
                )
                .run(ctx -> assertThat(ctx).hasFailed());

        // Multiple ScheduleWakeupChannel beans without @Primary fail fast
        contextRunner
                .withBean("ch1", ScheduleWakeupChannel.class, () -> new ScheduleWakeupChannel() {})
                .withBean("ch2", ScheduleWakeupChannel.class, () -> new ScheduleWakeupChannel() {})
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.wakeup.enabled=true"
                )
                .run(ctx -> assertThat(ctx).hasFailed()
                        .getFailure()
                        .isInstanceOf(BeanCreationException.class)
                        .hasRootCauseInstanceOf(NoUniqueBeanDefinitionException.class)
                        .hasStackTraceContaining("ScheduleWakeupChannel"));

        // Optional Redis classes absent -> PG / pure JDBC still loads cleanly without ClassNotFound
        contextRunner
                .withClassLoader(new FilteredClassLoader("dev.openhusky.cluster.redis", "redis.clients"))
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.pg-notify-channel=oh_pg_only",
                        "openhusky.wakeup.enabled=true"
                )
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(ScheduleWakeupChannel.class);
                    assertThat(ctx.getBean(ScheduleStore.class).wakeupChannel()).isPresent();
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class BaseConfig {
        @Bean
        DataSource dataSource() {
            JdbcDataSource ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:sched_notify_" + UUID.randomUUID().toString().replace("-", "")
                    + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
            ds.setUser("sa");
            ds.setPassword("");
            return ds;
        }

        @Bean
        LlmProvider llmProvider() {
            return (req, sig, onEvent) -> new ChatResponse(
                    Message.AssistantMessage.text("ok"),
                    StopReason.END_TURN,
                    new TokenUsage(4, 2, 0, 0),
                    "gpt-4.1"
            );
        }
    }
}
