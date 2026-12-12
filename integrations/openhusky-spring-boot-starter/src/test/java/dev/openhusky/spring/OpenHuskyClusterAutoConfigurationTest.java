package dev.openhusky.spring;

import dev.openhusky.a2a.server.A2aTaskRunner;
import dev.openhusky.a2a.server.A2aTaskStore;
import dev.openhusky.a2a.server.InMemoryA2aTaskStore;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcSessionLeaseManager;
import dev.openhusky.cluster.jdbc.a2a.JdbcA2aTaskStore;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.cluster.InMemoryRunControlPlane;
import dev.openhusky.core.cluster.InMemorySessionLeaseManager;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.ApprovalMode;
import dev.openhusky.core.runtime.ConcurrentRunPolicy;
import dev.openhusky.core.runtime.ModelBindingResolver;
import dev.openhusky.core.runtime.PendingApprovalPolicy;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.runtime.RuntimeShuttingDownException;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.StaleSessionWriteException;
import dev.openhusky.session.jdbc.JdbcFencingGuard;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;

import javax.sql.DataSource;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OpenHuskyClusterAutoConfigurationTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class,
                    OpenHuskyA2aAutoConfiguration.class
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
                Message.AssistantMessage.text("hello-cluster"),
                StopReason.END_TURN,
                new TokenUsage(8, 4, 0, 0),
                "gpt-4.1"
        );
    }

    @Test
    void defaultInMemoryModeDoesNotActivateJdbcClusterBeans() {
        DataSource ds = newH2DataSource("default_inmem");
        contextRunner
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyClusterAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SessionStore.class)).isInstanceOf(InMemorySessionStore.class);
                    assertThat(context).doesNotHaveBean(JdbcSessionStore.class);
                    assertThat(context).doesNotHaveBean(SessionLeaseManager.class);
                    assertThat(context).doesNotHaveBean(RunControlPlane.class);
                    assertThat(context).doesNotHaveBean(EventStreamLog.class);
                    assertThat(context.getBean(A2aTaskStore.class)).isInstanceOf(InMemoryA2aTaskStore.class);
                    assertThat(context).doesNotHaveBean(JdbcA2aTaskStore.class);

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.approvalMode()).isEqualTo(ApprovalMode.BLOCKING);
                    assertThat(runtime.concurrentRunPolicy()).isEqualTo(ConcurrentRunPolicy.REJECT);
                    assertThat(runtime.pendingApprovalPolicy()).isEqualTo(PendingApprovalPolicy.SUPERSEDE_AND_CONTINUE);
                    assertThat(runtime.leaseTtl()).isEqualTo(Duration.ofSeconds(30));
                });
    }

    @Test
    void jdbcModeAutoWiresAllClusterBeansPoliciesAndEventStreamLog() {
        DataSource ds = newH2DataSource("jdbc_cluster");
        ModelBindingResolver resolver = (providerId, modelId, effort, principal) -> Optional.empty();

        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.table-prefix=oh_test_",
                        "openhusky.cluster.approval-mode=suspend",
                        "openhusky.cluster.concurrent-run-policy=follow-up",
                        "openhusky.cluster.pending-approval-policy=reject-until-resolved",
                        "openhusky.cluster.lease-ttl=45s",
                        "openhusky.cluster.control-poll-interval=50ms",
                        "openhusky.cluster.event-stream-poll-interval=25ms"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyClusterAutoConfigurationTest::echoProvider)
                .withBean(ModelBindingResolver.class, () -> resolver)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SessionStore.class)).isInstanceOf(JdbcSessionStore.class);
                    assertThat(context.getBean(SessionLeaseManager.class)).isInstanceOf(JdbcSessionLeaseManager.class);
                    assertThat(context.getBean(RunControlPlane.class)).isInstanceOf(JdbcRunControlPlane.class);
                    assertThat(context.getBean(EventStreamLog.class)).isInstanceOf(JdbcEventStreamLog.class);
                    assertThat(context.getBean(A2aTaskStore.class)).isInstanceOf(JdbcA2aTaskStore.class);

                    JdbcA2aTaskStore a2aTaskStore = context.getBean(JdbcA2aTaskStore.class);
                    assertThat(a2aTaskStore.tablePrefix()).isEqualTo("oh_test_");

                    JdbcSessionStore store = context.getBean(JdbcSessionStore.class);
                    assertThat(store.tablePrefix()).isEqualTo("oh_test_");

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.sessionStore()).isSameAs(store);
                    assertThat(runtime.leaseManager()).isSameAs(context.getBean(SessionLeaseManager.class));
                    assertThat(runtime.controlPlane()).isSameAs(context.getBean(RunControlPlane.class));
                    assertThat(runtime.modelBindingResolver()).isSameAs(resolver);
                    assertThat(runtime.approvalMode()).isEqualTo(ApprovalMode.SUSPEND);
                    assertThat(runtime.concurrentRunPolicy()).isEqualTo(ConcurrentRunPolicy.FOLLOW_UP);
                    assertThat(runtime.pendingApprovalPolicy()).isEqualTo(PendingApprovalPolicy.REJECT_UNTIL_RESOLVED);
                    assertThat(runtime.leaseTtl()).isEqualTo(Duration.ofSeconds(45));

                    AgUiRunner runner = context.getBean(AgUiRunner.class);
                    assertThat(runner.eventStreamLog()).isSameAs(context.getBean(EventStreamLog.class));

                    A2aTaskRunner a2aRunner = context.getBean(A2aTaskRunner.class);
                    assertThat(a2aRunner.taskStore()).isSameAs(a2aTaskStore);

                    // Execute a real turn backed by H2 JDBC session + lease + control plane
                    RunResult res = runtime.openSession("jdbc-s1", Principal.of("alice", "acme"))
                            .prompt("Hello cluster");
                    assertThat(res.finalText()).isEqualTo("hello-cluster");
                    assertThat(store.getHeader("jdbc-s1")).isPresent();
                });
    }

    @Test
    void customClusterBeansBackOffCleanlyInJdbcMode() {
        DataSource ds = newH2DataSource("jdbc_backoff");
        SessionLeaseManager customLeases = new InMemorySessionLeaseManager();
        RunControlPlane customControl = new InMemoryRunControlPlane();
        A2aTaskStore customA2aStore = new InMemoryA2aTaskStore(64);

        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyClusterAutoConfigurationTest::echoProvider)
                .withBean(SessionLeaseManager.class, () -> customLeases)
                .withBean(RunControlPlane.class, () -> customControl)
                .withBean(A2aTaskStore.class, () -> customA2aStore)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SessionStore.class)).isInstanceOf(JdbcSessionStore.class);
                    assertThat(context.getBean(SessionLeaseManager.class)).isSameAs(customLeases);
                    assertThat(context.getBean(RunControlPlane.class)).isSameAs(customControl);
                    assertThat(context.getBean(A2aTaskStore.class)).isSameAs(customA2aStore);
                    assertThat(context.getBean(A2aTaskRunner.class).taskStore()).isSameAs(customA2aStore);
                    assertThat(context.getBean(AgentRuntime.class).leaseManager()).isSameAs(customLeases);
                    assertThat(context.getBean(AgentRuntime.class).controlPlane()).isSameAs(customControl);
                });
    }

    @Test
    void jdbcModeWithoutOptionalJdbcModulesOnClasspathStartsCleanly() {
        DataSource ds = newH2DataSource("jdbc_missing_classes");
        contextRunner
                .withClassLoader(new FilteredClassLoader(
                        JdbcSessionStore.class,
                        JdbcSessionLeaseManager.class,
                        JdbcRunControlPlane.class,
                        JdbcEventStreamLog.class,
                        JdbcA2aTaskStore.class,
                        AgUiRunner.class,
                        A2aTaskRunner.class
                ))
                .withPropertyValues("openhusky.cluster.mode=jdbc")
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyClusterAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SessionStore.class)).isInstanceOf(InMemorySessionStore.class);
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                });
    }

    @Test
    void jdbcModeStartsCleanlyWhenOpenHuskyA2aIsAbsentFromClasspath() {
        DataSource ds = newH2DataSource("jdbc_missing_a2a");
        contextRunner
                .withClassLoader(new FilteredClassLoader("dev.openhusky.a2a"))
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyClusterAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SessionStore.class)).isInstanceOf(JdbcSessionStore.class);
                    assertThat(context.getBean(SessionLeaseManager.class)).isInstanceOf(JdbcSessionLeaseManager.class);
                    assertThat(context.getBean(RunControlPlane.class)).isInstanceOf(JdbcRunControlPlane.class);
                    assertThat(context.getBean(EventStreamLog.class)).isInstanceOf(JdbcEventStreamLog.class);
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                });
    }

    @Test
    void smartLifecycleStopInvokesGracefulShutdownAndRejectsNewRuns() {
        contextRunner
                .withPropertyValues("openhusky.cluster.graceful-shutdown-timeout=1s")
                .withBean(LlmProvider.class, OpenHuskyClusterAutoConfigurationTest::echoProvider)
                .run(context -> {
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    SmartLifecycle lifecycle = context.getBean(
                            "openHuskyRuntimeGracefulShutdownLifecycle", SmartLifecycle.class);
                    assertThat(lifecycle.isRunning()).isTrue();
                    assertThat(runtime.isShuttingDown()).isFalse();

                    // Normal run works before stop
                    RunResult beforeStop = runtime.openSession("s-life-1", Principal.anonymous()).prompt("hi");
                    assertThat(beforeStop.finalText()).isEqualTo("hello-cluster");

                    // Trigger graceful stop (as Spring does on SIGTERM)
                    lifecycle.stop();
                    assertThat(lifecycle.isRunning()).isFalse();
                    assertThat(runtime.isShuttingDown()).isTrue();

                    // New runs are immediately rejected with RuntimeShuttingDownException
                    assertThatThrownBy(() -> runtime.openSession("s-life-2", Principal.anonymous()).prompt("after stop"))
                            .isInstanceOf(RuntimeShuttingDownException.class);
                });
    }

    @Test
    void jdbcClusterAutoWiresFencingGuardAndCustomSessionTablePrefixEndToEnd() {
        DataSource ds = newH2DataSource("jdbc_fencing_wiring");
        contextRunner
                .withPropertyValues(
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.cluster.table-prefix=cl_pref_",
                        "openhusky.session.jdbc.table-prefix=sess_pref_"
                )
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyClusterAutoConfigurationTest::echoProvider)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(JdbcFencingGuard.class);

                    JdbcSessionStore store = context.getBean(JdbcSessionStore.class);
                    JdbcSessionLeaseManager leaseManager = context.getBean(JdbcSessionLeaseManager.class);
                    assertThat(store.tablePrefix()).isEqualTo("sess_pref_");
                    assertThat(leaseManager.tablePrefix()).isEqualTo("cl_pref_");
                    assertThat(leaseManager.sessionTablePrefix()).isEqualTo("sess_pref_");

                    // Acquire lease 1 (no write), release (RFC-028 advances fencing token -> 2), acquire lease 2 (token -> 3) -> stale token 1 rejected via wired JdbcFencingGuard!
                    String sid = "spring-fenced-s1";
                    SessionLease lease1 = leaseManager.tryAcquire(sid, "pod-1", "prompt", Duration.ofSeconds(30)).orElseThrow();
                    assertThat(lease1.fencingToken()).isEqualTo(1L);
                    lease1.close();

                    SessionLease lease2 = leaseManager.tryAcquire(sid, "pod-2", "prompt", Duration.ofSeconds(30)).orElseThrow();
                    assertThat(lease2.fencingToken()).isEqualTo(3L);

                    assertThatThrownBy(() -> store.appendToLeafFenced(sid, 1L, parent ->
                            new SessionEntry.MessageEntry("e-stale", parent, Instant.now(), Message.UserMessage.of("stale"))))
                            .isInstanceOf(StaleSessionWriteException.class);
                    assertThat(store.getHeader(sid)).isEmpty();

                    store.appendToLeafFenced(sid, lease2.fencingToken(), parent ->
                            new SessionEntry.MessageEntry("e-ok", parent, Instant.now(), Message.UserMessage.of("valid")));
                    assertThat(store.currentLeafId(sid)).contains("e-ok");
                    lease2.close();
                });
    }
}
