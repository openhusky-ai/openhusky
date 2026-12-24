package dev.openhusky.spring;

import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcTurnStore;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.TurnWakeupChannel;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.beans.factory.NoUniqueBeanDefinitionException;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyRfc030AutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyDurableAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class
            ));

    private static LlmProvider echoProvider() {
        return (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"),
                StopReason.END_TURN,
                new TokenUsage(4, 2, 0, 0),
                "gpt-4.1"
        );
    }

    private static DataSource newH2PostgresDs(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    @Test
    void bindsNewPropertiesAndInjectsCustomWakeupChannelAndCoalesceWindow() {
        TurnWakeupChannel customChannel = new TurnWakeupChannel() {};

        contextRunner
                .withBean(LlmProvider.class, OpenHuskyRfc030AutoConfigurationTest::echoProvider)
                .withBean(EventStreamLog.class, InMemoryEventStreamLog::new)
                .withBean("customWakeup", TurnWakeupChannel.class, () -> customChannel)
                .withPropertyValues(
                        "openhusky.durable.enabled=true",
                        "openhusky.durable.worker-enabled=false",
                        "openhusky.durable.poll-interval=150ms",
                        "openhusky.durable.max-poll-interval=4s",
                        "openhusky.wakeup.enabled=true",
                        "openhusky.wakeup.schedule-poll-interval=300ms",
                        "openhusky.wakeup.schedule-max-poll-interval=12s",
                        "openhusky.agui.durable-delta-coalesce-window=45ms"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    DurableTurnRuntime durable = context.getBean(DurableTurnRuntime.class);
                    assertThat(durable.pollInterval()).isEqualTo(Duration.ofMillis(150));
                    assertThat(durable.maxPollInterval()).isEqualTo(Duration.ofSeconds(4));
                    assertThat(durable.wakeupChannel()).isSameAs(customChannel);

                    ScheduleDispatcher scheduler = context.getBean(ScheduleDispatcher.class);
                    assertThat(scheduler.pollInterval()).isEqualTo(Duration.ofMillis(300));
                    assertThat(scheduler.maxPollInterval()).isEqualTo(Duration.ofSeconds(12));

                    DurableAgUiStreamBridge bridge = context.getBean(DurableAgUiStreamBridge.class);
                    assertThat(bridge.deltaCoalesceWindow()).isEqualTo(Duration.ofMillis(45));
                });
    }

    @Test
    void failsFastWhenMultipleTurnWakeupChannelBeansExistWithoutPrimary() {
        contextRunner
                .withBean(LlmProvider.class, OpenHuskyRfc030AutoConfigurationTest::echoProvider)
                .withBean("ch1", TurnWakeupChannel.class, () -> new TurnWakeupChannel() {})
                .withBean("ch2", TurnWakeupChannel.class, () -> new TurnWakeupChannel() {})
                .withPropertyValues(
                        "openhusky.durable.enabled=true",
                        "openhusky.durable.worker-enabled=false"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .isInstanceOf(BeanCreationException.class)
                            .hasRootCauseInstanceOf(NoUniqueBeanDefinitionException.class)
                            .hasStackTraceContaining("TurnWakeupChannel");
                });
    }

    @Test
    void jdbcPgNotifyChannelWiresTurnWakeupChannelBeanIntoControlPlaneTurnStoreAndDurableRuntime() {
        DataSource ds = newH2PostgresDs("spring_pg_wakeup");
        contextRunner
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyRfc030AutoConfigurationTest::echoProvider)
                .withPropertyValues(
                        "openhusky.session.store=jdbc",
                        "openhusky.session.jdbc.schema-auto-init=true",
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.pg-notify-channel=oh_wakeup_chan",
                        "openhusky.cluster.pg-fallback-poll-interval=6s",
                        "openhusky.durable.enabled=true",
                        "openhusky.durable.worker-enabled=false"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(TurnWakeupChannel.class);
                    assertThat(context).hasSingleBean(JdbcRunControlPlane.class);
                    assertThat(context).hasSingleBean(JdbcTurnStore.class);

                    TurnWakeupChannel wakeupBean = context.getBean(TurnWakeupChannel.class);
                    JdbcTurnStore turnStore = context.getBean(JdbcTurnStore.class);
                    DurableTurnRuntime durable = context.getBean(DurableTurnRuntime.class);

                    assertThat(turnStore.wakeupChannel()).contains(wakeupBean);
                    assertThat(durable.wakeupChannel()).isSameAs(wakeupBean);
                    assertThat(context.getBean(OpenHuskyProperties.class).getCluster().getPgFallbackPollInterval())
                            .isEqualTo(Duration.ofSeconds(6));
                });
    }

    @Test
    void legacyLongPollIntervalsWorkWithoutSettingMaxPollInterval() {
        contextRunner
                .withBean(LlmProvider.class, OpenHuskyRfc030AutoConfigurationTest::echoProvider)
                .withPropertyValues(
                        "openhusky.durable.enabled=true",
                        "openhusky.durable.worker-enabled=false",
                        "openhusky.durable.poll-interval=2s",
                        "openhusky.wakeup.enabled=true",
                        "openhusky.wakeup.schedule-poll-interval=10s"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    DurableTurnRuntime durable = context.getBean(DurableTurnRuntime.class);
                    assertThat(durable.pollInterval()).isEqualTo(Duration.ofSeconds(2));
                    assertThat(durable.maxPollInterval()).isEqualTo(Duration.ofSeconds(2));

                    ScheduleDispatcher scheduler = context.getBean(ScheduleDispatcher.class);
                    assertThat(scheduler.pollInterval()).isEqualTo(Duration.ofSeconds(10));
                    assertThat(scheduler.maxPollInterval()).isEqualTo(Duration.ofSeconds(10));
                });
    }
}
