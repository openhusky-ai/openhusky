package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiEvent;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.agui.InMemoryEventStreamLog;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.StreamEvent;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.cluster.jdbc.JdbcApprovalStore;
import dev.openhusky.cluster.jdbc.JdbcCluster;
import dev.openhusky.cluster.jdbc.JdbcRunControlPlane;
import dev.openhusky.cluster.jdbc.JdbcSessionLeaseManager;
import dev.openhusky.cluster.jdbc.JdbcToolExecutionJournal;
import dev.openhusky.cluster.jdbc.JdbcTurnStore;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.cluster.RunControlPlane;
import dev.openhusky.core.durable.AdmissionInputSanitizer;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableException;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.durable.TurnSubmission;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.DurableInfrastructure;
import dev.openhusky.core.runtime.RuntimeInfrastructure;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.otel.OtelDurableTurnObserver;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.jdbc.JdbcSessionStore;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.web.servlet.DispatcherServletAutoConfiguration;
import org.springframework.boot.autoconfigure.web.servlet.WebMvcAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Verification of RFC-028 Step 3 Spring Boot {@code openhusky.durable.*} auto-configuration
 * and Spring MVC {@code /turns} endpoints.
 */
class OpenHuskyDurableAutoConfigurationTest {

    private static final ObjectMapper MAPPER = ProviderConfig.sharedObjectMapper();

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyJdbcSessionAutoConfiguration.class,
                    OpenHuskyClusterAutoConfiguration.class,
                    OpenHuskyOtelAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyDurableAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class
            ));

    private final WebApplicationContextRunner webContextRunner = new WebApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    DispatcherServletAutoConfiguration.class,
                    WebMvcAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyDurableAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class,
                    OpenHuskyAgUiMvcAutoConfiguration.class
            ));

    private static LlmProvider simpleProvider() {
        return (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("durable-spring-ok"),
                StopReason.END_TURN,
                new TokenUsage(5, 3, 0, 0),
                "gpt-4.1");
    }

    @Test
    void customRuntimeMustBindTheWholeDurableBundle() {
        var infra = DurableInfrastructure.inMemory();
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(DurableInfrastructure.class, () -> infra)
                .withBean(AgentRuntime.class, () -> AgentRuntime.builder().infrastructure(infra.runtime()).build())
                .withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false")
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                        .hasStackTraceContaining("turnStore"));
    }

    @Test
    void customRuntimeMustMatchDirectBundleEvenWithoutWorkers() {
        var base = RuntimeInfrastructure.inMemory();
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(RuntimeInfrastructure.class, () -> base)
                .withBean(AgentRuntime.class, () -> AgentRuntime.builder().sessionStore(base.sessionStore()).build())
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                        .hasStackTraceContaining("leaseManager"));
    }

    @Test
    void customRuntimeCannotBypassConflictingIndividualBeansWithDirectBundle() {
        var base = RuntimeInfrastructure.inMemory();
        var otherSessions = new InMemorySessionStore();
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(RuntimeInfrastructure.class, () -> base)
                .withBean(SessionStore.class, () -> otherSessions)
                .withBean(AgentRuntime.class, () -> AgentRuntime.builder().infrastructure(base).build())
                .run(context -> assertThat(context.getStartupFailure()).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("sessionStore"));
    }

    @Test
    void customRuntimeCannotBypassConflictingIndividualBeansWithDurableBundle() {
        var infra = DurableInfrastructure.inMemory();
        var other = DurableInfrastructure.inMemory();
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(DurableInfrastructure.class, () -> infra)
                .withBean(SessionStore.class, () -> other.runtime().sessionStore())
                .withBean(AgentRuntime.class, () -> AgentRuntime.builder().infrastructure(infra).build())
                .withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false")
                .run(context -> assertThat(context.getStartupFailure()).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("sessionStore"));
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(DurableInfrastructure.class, () -> infra)
                .withBean(TurnStore.class, other::turnStore)
                .withBean(AgentRuntime.class, () -> AgentRuntime.builder().infrastructure(infra).build())
                .withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false")
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                        .hasStackTraceContaining("turnStore"));
    }

    @Test
    void directBundleSuppliesCoordinationWithoutStartingDurable() {
        var base = RuntimeInfrastructure.inMemory();
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(RuntimeInfrastructure.class, () -> base)
                .run(context -> {
                    var runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.sessionStore()).isSameAs(base.sessionStore());
                    assertThat(runtime.leaseManager()).isSameAs(base.leaseManager());
                    assertThat(runtime.controlPlane()).isSameAs(base.controlPlane());
                    assertThat(runtime.approvalStore()).isSameAs(base.approvalStore());
                    assertThat(runtime.turnStore()).isNull();
                    assertThat(context).doesNotHaveBean(DurableTurnRuntime.class);
                });
    }

    @Test
    void durableDefaultsExtendRuntimeBundleAndReuseIndividualBeans() {
        var base = RuntimeInfrastructure.inMemory();
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(RuntimeInfrastructure.class, () -> base)
                .withBean(SessionStore.class, base::sessionStore)
                .withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false")
                .run(context -> {
                    var worker = context.getBean(DurableTurnRuntime.class);
                    var turns = context.getBean(InMemoryTurnStore.class);
                    assertThat(worker.turnStore()).isSameAs(turns);
                    assertThat(worker.agentRuntime().turnStore()).isSameAs(turns);
                    assertThat(worker.toolExecutionJournal()).isSameAs(worker.agentRuntime().toolExecutionJournal());
                    assertThat(turns.sessionStore()).isSameAs(base.sessionStore());
                    assertThat(turns.approvalStore()).isSameAs(base.approvalStore());
                    assertThat(turns.leaseManager()).isSameAs(base.leaseManager());
                });
    }

    @Test
    void durableBundleSharesJdbcStoresAndRemainsExternallyOwnedAfterContextClose() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (var cluster = JdbcCluster.builder(ds).tablePrefix("app_").schemaAutoInit(true).build()) {
            var infra = cluster.durableInfrastructure();
            contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                    .withBean(DataSource.class, () -> ds)
                    .withBean(DurableInfrastructure.class, () -> infra)
                    .withPropertyValues("openhusky.cluster.mode=jdbc", "openhusky.cluster.schema-auto-init=true",
                            "openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false")
                    .run(context -> {
                        var worker = context.getBean(DurableTurnRuntime.class);
                        var runtime = context.getBean(AgentRuntime.class);
                        assertThat(context).hasSingleBean(SessionStore.class).hasSingleBean(TurnStore.class);
                        assertThat(runtime.sessionStore()).isSameAs(cluster.sessionStore());
                        assertThat(runtime.leaseManager()).isSameAs(cluster.leaseManager());
                        assertThat(runtime.controlPlane()).isSameAs(cluster.controlPlane());
                        assertThat(runtime.approvalStore()).isSameAs(cluster.approvalStore());
                        assertThat(runtime.turnStore()).isSameAs(cluster.turnStore());
                        assertThat(runtime.toolExecutionJournal()).isSameAs(cluster.toolExecutionJournal());
                        assertThat(worker.turnStore()).isSameAs(runtime.turnStore());
                        assertThat(worker.toolExecutionJournal()).isSameAs(runtime.toolExecutionJournal());
                        assertThat(worker.approvalStore()).isSameAs(runtime.approvalStore());
                        worker.submit(Principal.anonymous(), TurnSubmission.builder("s", "hello").turnId("t").build());
                        assertThat(worker.processNextTurnOnce()).isTrue();
                    });
            assertThat(cluster.turnStore().getTurn("t").orElseThrow().finalOutputText()).isEqualTo("durable-spring-ok");
            var nudged = new CountDownLatch(1);
            try (var subscription = cluster.controlPlane().subscribeNudge("s", nudged::countDown);
                 var publisher = JdbcRunControlPlane.builder(ds).tablePrefix("app_").build()) {
                publisher.publish(new RunControlPlane.Command.Abort("wake", "s", null, "wake up", "u", Instant.now()));
                assertThat(nudged.await(3, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    @Test
    void jdbcBacksOffForIndividualSessionOverrideAndForMemoryBundle() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var runner = contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(DataSource.class, () -> ds)
                .withPropertyValues("openhusky.cluster.mode=jdbc", "openhusky.cluster.schema-auto-init=true");
        var sessions = new InMemorySessionStore();
        runner.withBean(SessionStore.class, () -> sessions).run(context -> {
            assertThat(context).doesNotHaveBean(JdbcSessionStore.class);
            assertThat(context.getBean(AgentRuntime.class).sessionStore()).isSameAs(sessions);
        });
        var infra = DurableInfrastructure.inMemory();
        runner.withBean(DurableInfrastructure.class, () -> infra)
                .withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false")
                .run(context -> {
                    assertThat(context).doesNotHaveBean(JdbcSessionStore.class).doesNotHaveBean(JdbcSessionLeaseManager.class)
                            .doesNotHaveBean(JdbcRunControlPlane.class).doesNotHaveBean(JdbcApprovalStore.class)
                            .doesNotHaveBean(JdbcTurnStore.class).doesNotHaveBean(JdbcToolExecutionJournal.class);
                    assertThat(context.getBean(DurableTurnRuntime.class).turnStore()).isSameAs(infra.turnStore());
                });
    }

    @Test
    void conflictingExplicitSessionBeanFailsAtRuntimeBuild() {
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(RuntimeInfrastructure.class, RuntimeInfrastructure::inMemory)
                .withBean(SessionStore.class, InMemorySessionStore::new)
                .run(context -> assertThat(context.getStartupFailure()).hasRootCauseInstanceOf(IllegalStateException.class)
                        .hasStackTraceContaining("sessionStore"));
    }

    @Test
    void disabledByDefaultCreatesZeroDurableBeans() {
        contextRunner
                .withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .run(context -> {
                    assertThat(context).doesNotHaveBean(DurableTurnRuntime.class);
                    assertThat(context).doesNotHaveBean(TurnStore.class);
                    assertThat(context).doesNotHaveBean(ToolExecutionJournal.class);
                    assertThat(context).doesNotHaveBean(ApprovalStore.class);
                    assertThat(context).doesNotHaveBean(OtelDurableTurnObserver.class);
                    assertThat(context.getBean(AgUiRunner.class).durableTurnRuntime()).isNull();
                });
    }

    @Test
    void enabledInMemoryWiresDurableBeansOtelObserverAndAgUiRunner() {
        var reader = InMemoryMetricReader.create();
        contextRunner
                .withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(OpenTelemetry.class, () -> OpenTelemetrySdk.builder()
                        .setMeterProvider(SdkMeterProvider.builder().registerMetricReader(reader).build()).build())
                .withPropertyValues(
                        "openhusky.durable.enabled=true",
                        "openhusky.durable.worker-enabled=false",
                        "openhusky.durable.max-concurrent-turns=4",
                        "openhusky.durable.default-max-attempts=5",
                        "openhusky.durable.max-yields=7"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(InMemoryTurnStore.class);
                    assertThat(context).hasSingleBean(InMemoryToolExecutionJournal.class);
                    assertThat(context).hasSingleBean(InMemoryApprovalStore.class);
                    assertThat(context).hasSingleBean(DurableTurnRuntime.class);
                    assertThat(context).hasSingleBean(OtelDurableTurnObserver.class);
                    DurableTurnRuntime durable = context.getBean(DurableTurnRuntime.class);
                    assertThat(durable.isWorkerEnabled()).isFalse();
                    var turn = durable.submit(Principal.anonymous(), TurnSubmission.builder("legacy", "hello").build());
                    assertThat(turn.maxYields()).isEqualTo(7);
                    assertThat(reader.collectAllMetrics()).anyMatch(m ->
                            m.getName().equals("openhusky.durable.turns.cleanup_backlog")
                                    && m.getLongGaugeData().getPoints().size() == 1);
                    assertThat(context.getBean(AgUiRunner.class).durableTurnRuntime()).isSameAs(durable);
                });
    }

    @Test
    void durableDefaultsPersistWhenSubmissionOmitsOverrides() {
        contextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false",
                        "openhusky.durable.default-max-attempts=8", "openhusky.durable.default-max-yields=12")
                .run(context -> {
                    var durable = context.getBean(DurableTurnRuntime.class);
                    var turn = durable.submit(Principal.anonymous(), TurnSubmission.builder("s", "hello").build());
                    var persisted = context.getBean(TurnStore.class).getTurn(turn.turnId()).orElseThrow();
                    assertThat(persisted.maxAttempts()).isEqualTo(8);
                    assertThat(persisted.maxYields()).isEqualTo(12);
                });
    }

    @Test
    void mvcEnforcesPersistedStreamOwnershipAndAdmissionRules() {
        webContextRunner.withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(SpringAgUiPrincipalResolver.class, () -> request ->
                        Principal.of("user", request.getHeader("X-Tenant")))
                .withBean(AdmissionInputSanitizer.class, () -> (principal, session, input) -> {
                    if (session.endsWith("_QUOTA_EXCEEDED")) {
                        throw new DurableException(session, "Bearer exampleSecret jdbc:h2:mem:privateDb");
                    }
                    return input;
                })
                .withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false",
                        "openhusky.runtime.session-access-policy=PRINCIPAL_ISOLATED")
                .run(context -> {
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();
                    var durable = context.getBean(DurableTurnRuntime.class);
                    durable.submit(Principal.of("user", "a"), TurnSubmission.builder("a", "hi").turnId("t").build());
                    durable.submit(Principal.of("user", "b"), TurnSubmission.builder("b", "hi").build());
                    for (String route : List.of("/steer", "/follow-up", "/abort")) {
                        mvc.perform(post("/agui" + route).header("X-Tenant", "b").contentType(MediaType.APPLICATION_JSON)
                                .content("{\"threadId\":\"a\",\"message\":\"stop\"}")).andExpect(status().isForbidden());
                    }
                    for (String path : List.of("/threads/a/status", "/turns/t", "/turns/t/events", "/turns/t/stream",
                            "/runs/t/stream", "/runs/t/stream?threadId=b")) {
                        mvc.perform(get("/agui" + path).header("X-Tenant", "b")).andExpect(status().isForbidden());
                    }
                    for (String path : List.of("/turns/t/events", "/turns/t/stream", "/runs/t/stream")) {
                        mvc.perform(get("/agui" + path).param("threadId", "b").header("X-Tenant", "a"))
                                .andExpect(status().isForbidden());
                    }
                    for (String field : List.of("\"source\":\"SUBAGENT\"", "\"source\":\"SCHEDULE\"",
                            "\"metadata\":{\"openhusky.subagent.taskId\":\"x\"}")) {
                        mvc.perform(post("/agui/turns").header("X-Tenant", "b").contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"sessionId\":\"b\",\"prompt\":\"hi\"," + field + "}"))
                                .andExpect(status().isBadRequest());
                    }
                    for (String code : List.of("SESSION_QUEUE_QUOTA_EXCEEDED", "TENANT_QUEUE_QUOTA_EXCEEDED",
                            "TURN_QUOTA_EXCEEDED")) {
                        var result = mvc.perform(post("/agui/turns").header("X-Tenant", "b")
                                        .contentType(MediaType.APPLICATION_JSON)
                                        .content("{\"sessionId\":\"" + code + "\",\"prompt\":\"hi\"}"))
                                .andExpect(status().isTooManyRequests()).andReturn();
                        assertThat(result.getResponse().getContentAsString()).doesNotContain("exampleSecret", "privateDb");
                    }
                });
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void delayedCompletionAfterPurgeCannotResurrectSpringStream(boolean jdbc) {
        var config = contextRunner.withBean(LlmProvider.class, () -> (req, signal, sink) -> {
            sink.accept(new StreamEvent.TextDelta("durable-spring-ok"));
            return simpleProvider().stream(req, signal, sink);
        }).withPropertyValues("openhusky.durable.enabled=true", "openhusky.durable.worker-enabled=false");
        if (jdbc) {
            var ds = new JdbcDataSource();
            ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
            config = config.withBean(DataSource.class, () -> ds).withPropertyValues("openhusky.session.store=jdbc",
                    "openhusky.session.jdbc.schema-auto-init=true", "openhusky.cluster.mode=jdbc",
                    "openhusky.cluster.schema-auto-init=true");
        } else {
            config = config.withBean(EventStreamLog.class, InMemoryEventStreamLog::new);
        }
        config.run(context -> {
            var worker = context.getBean(DurableTurnRuntime.class);
            var bridge = context.getBean(DurableAgUiStreamBridge.class);
            var log = context.getBean(EventStreamLog.class);
            var caller = Principal.of("alice", "tenant");
            var submission = TurnSubmission.builder("s", "hello").turnId("t").build();
            worker.submit(caller, submission);
            assertThat(worker.processNextTurnOnce()).isTrue();
            var old = worker.getTurn(caller, "t").orElseThrow();
            assertThat(log.isTerminal("t")).isTrue();
            assertThat(worker.turnStore().purgeTerminalBefore(Instant.now().plusSeconds(60), 1)).isOne();
            bridge.onTurnPurged("t", old.executionIncarnation());
            assertThat(log.streamMetadata("t")).isEmpty();
            bridge.onTurnCompleted(old, null);
            assertThat(log.streamMetadata("t")).isEmpty();
            bridge.onTurnSubmitted(old);
            assertThat(log.streamMetadata("t")).isEmpty();
            var next = worker.submit(caller, submission);
            assertThat(worker.processNextTurnOnce()).isTrue();
            assertThat(log.streamMetadata("t").orElseThrow().incarnation()).isEqualTo(next.executionIncarnation());
            assertThat(log.readAfter("t", 0, 100)).anyMatch(frame -> frame.event() instanceof AgUiEvent.TextMessageContent text
                    && "durable-spring-ok".equals(text.delta()));
            assertThat(log.isTerminal("t")).isTrue();
        });
    }

    @Test
    void enabledWithJdbcClusterWiresJdbcDurableStoresAndStreamBridge() {
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:spring_durable_" + UUID.randomUUID().toString().replace("-", "")
                + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        ds.setUser("sa");
        ds.setPassword("");

        contextRunner
                .withBean(DataSource.class, () -> ds)
                .withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withPropertyValues(
                        "openhusky.session.store=jdbc",
                        "openhusky.session.jdbc.schema-auto-init=true",
                        "openhusky.cluster.mode=jdbc",
                        "openhusky.cluster.schema-auto-init=true",
                        "openhusky.durable.enabled=true",
                        "openhusky.durable.worker-enabled=false"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(JdbcApprovalStore.class);
                    assertThat(context).hasSingleBean(JdbcTurnStore.class);
                    assertThat(context).hasSingleBean(JdbcToolExecutionJournal.class);
                    assertThat(context).hasSingleBean(JdbcEventStreamLog.class);
                    assertThat(context).hasSingleBean(DurableAgUiStreamBridge.class);
                    assertThat(context).hasSingleBean(DurableTurnRuntime.class);
                    assertThat(context.getBean(EventStreamLog.class)).isInstanceOf(JdbcEventStreamLog.class);
                    assertThat(context.getBean(AgUiRunner.class).durableStreamBridge())
                            .isSameAs(context.getBean(DurableAgUiStreamBridge.class));
                });
    }

    @Test
    void springMvcTurnsEndpointsSupportSubmitGetConflictAndCancel() throws Exception {
        webContextRunner
                .withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(SpringAgUiPrincipalResolver.class, () -> request -> {
                    String u = request.getHeader("X-User");
                    return (u == null || u.isBlank()) ? null : Principal.of(u, "t1");
                })
                .withPropertyValues(
                        "openhusky.durable.enabled=true",
                        "openhusky.durable.worker-enabled=false"
                )
                .run(context -> {
                    MockMvc mvc = MockMvcBuilders.webAppContextSetup(context).build();

                    // POST /agui/turns -> 202 Accepted with sanitized TurnView
                    MvcResult submitRes = mvc.perform(post("/agui/turns")
                                    .header("X-User", "alice")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                                            {"sessionId":"mvc-sess-1","prompt":"hello mvc","idempotencyKey":"mvc-idem-1"}
                                            """))
                            .andExpect(status().isAccepted())
                            .andExpect(jsonPath("$.sessionId").value("mvc-sess-1"))
                            .andExpect(jsonPath("$.status").value("QUEUED"))
                            .andReturn();

                    JsonNode submitted = MAPPER.readTree(submitRes.getResponse().getContentAsString());
                    String turnId = submitted.get("turnId").asText();
                    assertThat(submitted.has("leaseFencingToken")).isFalse();

                    // Duplicate idempotencyKey with different prompt -> 409 Conflict
                    mvc.perform(post("/agui/turns")
                                    .header("X-User", "alice")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("""
                                            {"sessionId":"mvc-sess-1","prompt":"DIFFERENT","idempotencyKey":"mvc-idem-1"}
                                            """))
                            .andExpect(status().isConflict());

                    // GET /agui/turns/{turnId} -> 200 OK
                    mvc.perform(get("/agui/turns/" + turnId)
                                    .header("X-User", "alice"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.turnId").value(turnId));

                    // POST /agui/turns/{turnId}/cancel -> 200 OK CANCELLED
                    mvc.perform(post("/agui/turns/" + turnId + "/cancel")
                                    .header("X-User", "alice")
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content("{\"reason\":\"cancelled via mvc\"}"))
                            .andExpect(status().isOk())
                            .andExpect(jsonPath("$.status").value("CANCELLED"));
                });
    }
}
