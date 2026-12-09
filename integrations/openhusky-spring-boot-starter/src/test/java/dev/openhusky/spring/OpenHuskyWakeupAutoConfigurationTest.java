package dev.openhusky.spring;

import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.AbortSignal;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.cluster.jdbc.JdbcBackgroundTaskStore;
import dev.openhusky.cluster.jdbc.JdbcScheduleStore;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.event.AgentEvent;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunOptions;
import dev.openhusky.core.runtime.WakeupRunOptionsResolver;
import dev.openhusky.core.schedule.InMemoryScheduleStore;
import dev.openhusky.core.schedule.OverlapPolicy;
import dev.openhusky.core.schedule.ScheduleDeliveryMode;
import dev.openhusky.core.schedule.ScheduleDispatcher;
import dev.openhusky.core.schedule.ScheduleKind;
import dev.openhusky.core.schedule.ScheduleQuotas;
import dev.openhusky.core.schedule.ScheduleRecord;
import dev.openhusky.core.schedule.ScheduleStatus;
import dev.openhusky.core.schedule.ScheduleStore;
import dev.openhusky.core.schedule.TimerCondition;
import dev.openhusky.core.subagent.BackgroundSubagentManager;
import dev.openhusky.core.subagent.BackgroundTaskStore;
import dev.openhusky.core.subagent.InMemoryBackgroundTaskStore;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolResult;
import dev.openhusky.session.SessionHeader;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenHuskyWakeupAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class
            ));

    private static DataSource newH2DataSource(String name) {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + name + "_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");
        return ds;
    }

    private static LlmProvider echoProvider() {
        return (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("hello-wakeup"),
                StopReason.END_TURN,
                new TokenUsage(8, 4, 0, 0),
                "gpt-4.1"
        );
    }

    @Test
    void defaultDisabledDoesNotCreateWakeupBeansButStillWiresWakeupRunOptionsResolver() {
        WakeupRunOptionsResolver resolver = ctx -> RunOptions.builder().systemPrompt("from-resolver").build();

        contextRunner
                .withBean(LlmProvider.class, OpenHuskyWakeupAutoConfigurationTest::echoProvider)
                .withBean(WakeupRunOptionsResolver.class, () -> resolver)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ScheduleDispatcher.class);
                    assertThat(context).doesNotHaveBean(BackgroundSubagentManager.class);
                    assertThat(context).doesNotHaveBean(ScheduleStore.class);
                    assertThat(context).doesNotHaveBean(BackgroundTaskStore.class);
                    assertThat(context).doesNotHaveBean("openHuskyWakeupLifecycle");
                    assertThat(context).doesNotHaveBean("openHuskyScheduleConditionCancelHook");

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.wakeupRunOptionsResolver()).isSameAs(resolver);
                    assertThat(runtime.tools()).doesNotContainKeys(
                            "schedule_wakeup", "schedule_recurring", "manage_schedules",
                            "send_subagent", "list_subagents", "get_subagent_result", "stop_subagent"
                    );
                });
    }

    @Test
    void conditionCancelHookActivatesWhenScheduleStoreExistsWithoutScheduleDispatcher() {
        ScheduleStore store = new InMemoryScheduleStore();

        contextRunner
                .withBean(LlmProvider.class, OpenHuskyWakeupAutoConfigurationTest::echoProvider)
                .withBean(ScheduleStore.class, () -> store)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(ScheduleDispatcher.class);
                    assertThat(context).hasBean("openHuskyScheduleConditionCancelHook");

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    runtime.sessionStore().create(SessionHeader.builder("s-cond-1")
                            .tenantId("acme").principalId("alice").build());
                    Instant now = Instant.now();
                    ScheduleRecord timer = new ScheduleRecord(
                            "sched-cond-1",
                            "s-cond-1",
                            "acme",
                            "alice",
                            ScheduleKind.ONCE_DELAY,
                            null,
                            null,
                            "UTC",
                            "check later",
                            ScheduleDeliveryMode.WAKEUP,
                            OverlapPolicy.INJECT_AT_STEP,
                            false,
                            false,
                            TimerCondition.TYPE_ON_ANY_INJECT,
                            null,
                            ScheduleStatus.ACTIVE,
                            now.plusSeconds(300),
                            null,
                            0,
                            1,
                            now.plusSeconds(3600),
                            0L,
                            0,
                            5,
                            null,
                            null,
                            null,
                            null,
                            Map.of(),
                            now,
                            now
                    );
                    store.create(timer, ScheduleQuotas.defaults());

                    runtime.deliverInject(
                            "s-cond-1",
                            Principal.of("alice", "acme"),
                            new RunControlPlane.Command.Inject(
                                    "inj-1",
                                    "s-cond-1",
                                    "subagent finished",
                                    "SUBAGENT",
                                    Map.of(),
                                    false,
                                    "subagent",
                                    now
                            ),
                            false
                    );

                    assertThat(store.get("sched-cond-1"))
                            .isPresent()
                            .get()
                            .extracting(ScheduleRecord::status)
                            .isEqualTo(ScheduleStatus.CANCELLED);

                    // Genuine human turn on an API pod without ScheduleDispatcher must also reset
                    // the shared autonomous wakeup counter in ScheduleStore
                    assertThat(store.tryIncrementAutonomousWakeup("s-cond-1", 5, now)).isTrue();
                    assertThat(store.getAutonomousWakeupCount("s-cond-1")).isEqualTo(1);
                    runtime.openSession("s-cond-1", Principal.of("alice", "acme")).prompt("Human check-in");
                    assertThat(store.getAutonomousWakeupCount("s-cond-1")).isZero();
                });
    }

    @Test
    void enabledWakeupCreatesBeansWithoutCircularDependenciesAndOrdersLifecyclePhases() {
        contextRunner
                .withPropertyValues(
                        "spring.main.allow-circular-references=false",
                        "openhusky.wakeup.enabled=true",
                        "openhusky.wakeup.schedule-poll-interval=250ms",
                        "openhusky.wakeup.schedule-claim-lease=45s",
                        "openhusky.wakeup.min-interval=30s",
                        "openhusky.wakeup.default-ttl=3d",
                        "openhusky.wakeup.default-max-fires=25",
                        "openhusky.wakeup.default-jitter-max-ms=1000",
                        "openhusky.wakeup.max-failures=4",
                        "openhusky.wakeup.max-active-per-session=8",
                        "openhusky.wakeup.max-active-per-tenant=150",
                        "openhusky.wakeup.max-autonomous-wakeups-without-human-input=20",
                        "openhusky.wakeup.max-concurrent-subagents-per-session=4",
                        "openhusky.wakeup.max-subagents-per-session=12",
                        "openhusky.wakeup.global-max-concurrent-subagents=16",
                        "openhusky.wakeup.subagent-timeout=5m",
                        "openhusky.wakeup.subagent-collect-window=100ms",
                        "openhusky.wakeup.allow-completion-wakeups=false"
                )
                .withBean(LlmProvider.class, OpenHuskyWakeupAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ScheduleStore.class)).isInstanceOf(InMemoryScheduleStore.class);
                    assertThat(context.getBean(BackgroundTaskStore.class)).isInstanceOf(InMemoryBackgroundTaskStore.class);
                    assertThat(context).hasSingleBean(ScheduleDispatcher.class);
                    assertThat(context).hasSingleBean(BackgroundSubagentManager.class);
                    assertThat(context).doesNotHaveBean("openHuskyScheduleConditionCancelHook");

                    ScheduleDispatcher dispatcher = context.getBean(ScheduleDispatcher.class);
                    assertThat(dispatcher.scheduleStore()).isSameAs(context.getBean(ScheduleStore.class));
                    assertThat(dispatcher.minInterval()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(dispatcher.defaultTtl()).isEqualTo(Duration.ofDays(3));
                    assertThat(dispatcher.defaultMaxFires()).isEqualTo(25);
                    assertThat(dispatcher.quotas()).isEqualTo(new ScheduleQuotas(8, 150));
                    assertThat(dispatcher.maxAutonomousWakeupsWithoutHumanInput()).isEqualTo(20);

                    BackgroundSubagentManager manager = context.getBean(BackgroundSubagentManager.class);
                    assertThat(manager.taskStore()).isSameAs(context.getBean(BackgroundTaskStore.class));

                    SmartLifecycle wakeupLifecycle = context.getBean("openHuskyWakeupLifecycle", SmartLifecycle.class);
                    SmartLifecycle runtimeLifecycle = context.getBean(
                            "openHuskyRuntimeGracefulShutdownLifecycle", SmartLifecycle.class);
                    assertThat(wakeupLifecycle.getPhase()).isEqualTo(SmartLifecycle.DEFAULT_PHASE - 50);
                    assertThat(runtimeLifecycle.getPhase()).isEqualTo(SmartLifecycle.DEFAULT_PHASE - 100);
                    assertThat(wakeupLifecycle.getPhase()).isGreaterThan(runtimeLifecycle.getPhase());
                    assertThat(wakeupLifecycle.isRunning()).isTrue();
                    assertThat(runtimeLifecycle.isRunning()).isTrue();

                    // Verify lazy toolkit tools are wired and execute cleanly without circular dependencies
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.tools()).containsKeys(
                            "schedule_wakeup", "schedule_recurring", "manage_schedules",
                            "send_subagent", "list_subagents", "get_subagent_result", "stop_subagent"
                    );

                    Principal principal = Principal.of("alice", "acme");
                    runtime.sessionStore().create(SessionHeader.builder("s-tool-1")
                            .tenantId("acme").principalId("alice").build());

                    ToolContext toolCtx = new ToolContext(
                            "s-tool-1", "run-1", "tc-1", principal, AbortSignal.none(), null, Map.of());
                    AgentTool manageSchedules = runtime.tools().get("manage_schedules");
                    ToolResult listSchedulesResult = manageSchedules.execute(toolCtx, Map.of("action", "list"));
                    assertThat(listSchedulesResult.isError()).isFalse();

                    AgentTool listSubagents = runtime.tools().get("list_subagents");
                    ToolResult listSubagentsResult = listSubagents.execute(toolCtx, Map.of());
                    assertThat(listSubagentsResult.isError()).isFalse();

                    // Stopping wakeup lifecycle closes ScheduleDispatcher before runtime graceful shutdown
                    wakeupLifecycle.stop();
                    assertThat(wakeupLifecycle.isRunning()).isFalse();
                    assertThat(runtime.isShuttingDown()).isFalse();
                    assertThatThrownBy(() -> dispatcher.scheduleOnceDelay(
                            "s-tool-1", principal, Duration.ofSeconds(60), "after close",
                            TimerCondition.none(), ScheduleDeliveryMode.WAKEUP, null, Map.of()))
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("closed");
                });
    }

    @Test
    void wakeupToolRegistrationCanBeDisabledIndividually() {
        contextRunner
                .withPropertyValues(
                        "openhusky.wakeup.enabled=true",
                        "openhusky.wakeup.register-schedule-tools=false",
                        "openhusky.wakeup.register-subagent-control-tools=false"
                )
                .withBean(LlmProvider.class, OpenHuskyWakeupAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ScheduleDispatcher.class);
                    assertThat(context).hasSingleBean(BackgroundSubagentManager.class);
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.tools()).doesNotContainKeys(
                            "schedule_wakeup", "schedule_recurring", "manage_schedules",
                            "send_subagent", "list_subagents", "get_subagent_result", "stop_subagent"
                    );
                });
    }

    @Test
    void jdbcClusterModeAutoWiresJdbcScheduleAndBackgroundTaskStores() {
        DataSource ds = newH2DataSource("jdbc_wakeup");

        contextRunner
                .withPropertyValues(
                        "spring.main.allow-circular-references=false",
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.table-prefix=oh_wk_",
                        "openhusky.wakeup.enabled=true",
                        "openhusky.wakeup.min-interval=10s"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyWakeupAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ScheduleStore.class)).isInstanceOf(JdbcScheduleStore.class);
                    assertThat(context.getBean(BackgroundTaskStore.class)).isInstanceOf(JdbcBackgroundTaskStore.class);

                    ScheduleDispatcher dispatcher = context.getBean(ScheduleDispatcher.class);
                    BackgroundSubagentManager manager = context.getBean(BackgroundSubagentManager.class);
                    assertThat(dispatcher.scheduleStore()).isSameAs(context.getBean(ScheduleStore.class));
                    assertThat(manager.taskStore()).isSameAs(context.getBean(BackgroundTaskStore.class));

                    // Exercise real H2 JDBC table persistence through auto-wired ScheduleDispatcher
                    Principal principal = Principal.of("alice", "acme");
                    ScheduleRecord created = dispatcher.scheduleOnceDelay(
                            "s-jdbc-wk-1",
                            principal,
                            Duration.ofSeconds(120),
                            "check order status",
                            TimerCondition.none(),
                            ScheduleDeliveryMode.WAKEUP,
                            "dedup-1",
                            Map.of()
                    );
                    assertThat(context.getBean(ScheduleStore.class).get(created.scheduleId())).isPresent();
                });
    }

    @Test
    void jdbcClusterModeWithWakeupDisabledStillProvidesJdbcStoresAndConditionCancelHook() {
        DataSource ds = newH2DataSource("jdbc_wakeup_api_pod");

        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.wakeup.enabled=false"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyWakeupAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(ScheduleStore.class)).isInstanceOf(JdbcScheduleStore.class);
                    assertThat(context.getBean(BackgroundTaskStore.class)).isInstanceOf(JdbcBackgroundTaskStore.class);
                    assertThat(context).doesNotHaveBean(ScheduleDispatcher.class);
                    assertThat(context).doesNotHaveBean(BackgroundSubagentManager.class);
                    assertThat(context).hasBean("openHuskyScheduleConditionCancelHook");
                });
    }

    @Test
    void agUiRunnerBeanClosesCleanlyOnSpringContextShutdown() {
        AtomicReference<AgentRuntime> runtimeRef = new AtomicReference<>();
        AtomicReference<EventStreamLog> logRef = new AtomicReference<>();

        contextRunner
                .withBean(LlmProvider.class, OpenHuskyWakeupAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeanFactory()
                            .getBeanDefinition("openHuskyAgUiRunner")
                            .getDestroyMethodName()).isEqualTo("close");

                    AgUiRunner runner = context.getBean(AgUiRunner.class);
                    runtimeRef.set(context.getBean(AgentRuntime.class));
                    logRef.set(runner.eventStreamLog());

                    // Before context close, runner's runtime event bridge captures direct runtime events
                    runtimeRef.get().emitRuntimeEvent(
                            "s-agui-open",
                            Principal.anonymous(),
                            new AgentEvent.RunStarted("s-agui-open", "run-open-1", Instant.now(), Map.of())
                    );
                    assertThat(logRef.get().threadIdForRun("run-open-1")).contains("s-agui-open");
                });

        // After context close, AgUiRunner.close() unregistered its listener from the SAME AgentRuntime
        runtimeRef.get().emitRuntimeEvent(
                "s-agui-after",
                Principal.anonymous(),
                new AgentEvent.RunStarted("s-agui-after", "run-after-1", Instant.now(), Map.of())
        );
        assertThat(logRef.get().threadIdForRun("run-after-1")).isEmpty();
    }
}
