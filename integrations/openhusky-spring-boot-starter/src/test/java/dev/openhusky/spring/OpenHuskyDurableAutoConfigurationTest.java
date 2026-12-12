package dev.openhusky.spring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.agui.DurableAgUiStreamBridge;
import dev.openhusky.agui.EventStreamLog;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.cluster.jdbc.JdbcApprovalStore;
import dev.openhusky.cluster.jdbc.JdbcToolExecutionJournal;
import dev.openhusky.cluster.jdbc.JdbcTurnStore;
import dev.openhusky.cluster.jdbc.agui.JdbcEventStreamLog;
import dev.openhusky.core.durable.ApprovalStore;
import dev.openhusky.core.durable.DurableTurnRuntime;
import dev.openhusky.core.durable.InMemoryApprovalStore;
import dev.openhusky.core.durable.InMemoryToolExecutionJournal;
import dev.openhusky.core.durable.InMemoryTurnStore;
import dev.openhusky.core.durable.ToolExecutionJournal;
import dev.openhusky.core.durable.TurnStore;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.otel.OtelDurableTurnObserver;
import io.opentelemetry.api.OpenTelemetry;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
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
import java.util.UUID;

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
        contextRunner
                .withBean(LlmProvider.class, OpenHuskyDurableAutoConfigurationTest::simpleProvider)
                .withBean(OpenTelemetry.class, OpenTelemetry::noop)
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
                    assertThat(context.getBean(AgUiRunner.class).durableTurnRuntime()).isSameAs(durable);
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
