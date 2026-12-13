package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.ContentBlock;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.agui.AgUiApprovalBroker;
import dev.openhusky.agui.AgUiRunner;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.context.ContextStrategy;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.otel.OpenHuskyOtel;
import dev.openhusky.session.InMemorySessionStore;
import dev.openhusky.session.JsonlSessionStore;
import dev.openhusky.session.SessionStore;
import dev.openhusky.session.sqlite.SqliteSessionStore;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyAutoConfigurationTest {

    @RegisterExtension
    static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskySqliteAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class,
                    OpenHuskyOtelAutoConfiguration.class,
                    OpenHuskyAgUiAutoConfiguration.class
            ));

    @Test
    void defaultAutoConfigurationCreatesCoreBeansWithFailClosedPermissions() {
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.api-key=sk-test-123"
                )
                .run(context -> {
                    assertThat(context).hasSingleBean(LlmProvider.class);
                    assertThat(context).hasSingleBean(LlmClient.class);
                    assertThat(context).hasSingleBean(ModelSpec.class);
                    assertThat(context).hasSingleBean(SessionStore.class);
                    assertThat(context).hasSingleBean(PermissionPolicy.class);
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                    assertThat(context.getBean(AgentRuntime.class).agentId()).isEqualTo("default");

                    assertThat(context.getBean(ModelSpec.class).id()).isEqualTo("gpt-4.1");
                    assertThat(context.getBean(SessionStore.class)).isInstanceOf(InMemorySessionStore.class);

                    PermissionPolicy policy = context.getBean(PermissionPolicy.class);
                    assertThat(policy.evaluate("arbitrary_tool")).isEqualTo(PermissionPolicy.Decision.DENY);
                });
    }

    @Test
    void customBeansBackOffCleanly() {
        LlmProvider customProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("custom"), StopReason.END_TURN, TokenUsage.ZERO, "custom-model");
        SessionStore customStore = new InMemorySessionStore();
        PermissionPolicy customPolicy = PermissionPolicy.allowAll();
        ModelSpec customModel = ModelSpec.custom("custom-model", 64_000, 4_096);

        contextRunner
                .withBean("customProvider", LlmProvider.class, () -> customProvider)
                .withBean("customStore", SessionStore.class, () -> customStore)
                .withBean("customPolicy", PermissionPolicy.class, () -> customPolicy)
                .withBean("customModel", ModelSpec.class, () -> customModel)
                .run(context -> {
                    assertThat(context.getBean(LlmProvider.class)).isSameAs(customProvider);
                    assertThat(context.getBean(SessionStore.class)).isSameAs(customStore);
                    assertThat(context.getBean(PermissionPolicy.class)).isSameAs(customPolicy);
                    assertThat(context.getBean(ModelSpec.class)).isSameAs(customModel);
                    assertThat(context).hasSingleBean(AgentRuntime.class);

                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.sessionStore()).isSameAs(customStore);
                    assertThat(runtime.permissionPolicy()).isSameAs(customPolicy);
                    assertThat(runtime.modelSpec()).isSameAs(customModel);
                });
    }

    @Test
    void customRuntimeAndClientBeansBackOffCleanly() {
        LlmProvider customProvider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "m");
        LlmClient customClient = LlmClient.of(customProvider);
        ModelSpec customModel = ModelSpec.custom("m", 16_000, 1_024);
        AgentRuntime customRuntime = AgentRuntime.builder()
                .llmClient(customClient)
                .model(customModel)
                .build();

        contextRunner
                .withBean("customClient", LlmClient.class, () -> customClient)
                .withBean("customModel", ModelSpec.class, () -> customModel)
                .withBean("customRuntime", AgentRuntime.class, () -> customRuntime)
                .run(context -> {
                    assertThat(context.getBean(LlmClient.class)).isSameAs(customClient);
                    assertThat(context.getBean(AgentRuntime.class)).isSameAs(customRuntime);
                });
    }

    @Test
    void agentRuntimeCustomizersExecuteInOrder() {
        OrderTracker tracker = new OrderTracker();
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=ollama",
                        "openhusky.provider.model=my-local-model",
                        "openhusky.provider.context-window=32000",
                        "openhusky.provider.max-output-tokens=4096"
                )
                .withUserConfiguration(OrderedCustomizersConfig.class)
                .withBean(OrderTracker.class, () -> tracker)
                .run(context -> {
                    assertThat(tracker.calls).containsExactly("first", "second");
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.systemPrompt()).isEqualTo("from-second");
                    assertThat(runtime.modelSpec().id()).isEqualTo("my-local-model");
                    assertThat(runtime.modelSpec().contextWindow()).isEqualTo(32_000);
                    assertThat(runtime.modelSpec().maxOutputTokens()).isEqualTo(4_096);
                });
    }

    @Test
    void jsonlAndSqliteStoresAndMissingPathValidation(@TempDir Path tempDir) {
        Path jsonlDir = tempDir.resolve("jsonl");
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=ollama",
                        "openhusky.session.store=jsonl",
                        "openhusky.session.path=" + jsonlDir
                )
                .run(context -> assertThat(context.getBean(SessionStore.class)).isInstanceOf(JsonlSessionStore.class));

        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=ollama",
                        "openhusky.session.store=jsonl"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("openhusky.session.path");
                });

        Path sqliteFile = tempDir.resolve("sessions.db");
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=ollama",
                        "openhusky.session.store=sqlite",
                        "openhusky.session.path=" + sqliteFile
                )
                .run(context -> assertThat(context.getBean(SessionStore.class)).isInstanceOf(SqliteSessionStore.class));

        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=ollama",
                        "openhusky.session.store=sqlite"
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("openhusky.session.path");
                });

        contextRunner
                .withClassLoader(new FilteredClassLoader(SqliteSessionStore.class))
                .withPropertyValues(
                        "openhusky.provider.type=ollama",
                        "openhusky.session.store=sqlite",
                        "openhusky.session.path=" + sqliteFile
                )
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("openhusky-session-sqlite");
                });
    }

    @Test
    void enabledFalseDisablesAllAutoConfiguration() {
        contextRunner
                .withPropertyValues(
                        "openhusky.enabled=false",
                        "openhusky.provider.type=openai",
                        "openhusky.provider.api-key=sk-test"
                )
                .run(context -> {
                    assertThat(context).doesNotHaveBean(LlmProvider.class);
                    assertThat(context).doesNotHaveBean(LlmClient.class);
                    assertThat(context).doesNotHaveBean(ModelSpec.class);
                    assertThat(context).doesNotHaveBean(SessionStore.class);
                    assertThat(context).doesNotHaveBean(PermissionPolicy.class);
                    assertThat(context).doesNotHaveBean(AgentRuntime.class);
                    assertThat(context).doesNotHaveBean(AgUiApprovalBroker.class);
                    assertThat(context).doesNotHaveBean(AgUiRunner.class);
                });
    }

    @Test
    void otelAutoConfigurationEmitsInvokeAgentAndExecuteToolSpans() {
        OTEL.clearSpans();
        AtomicInteger step = new AtomicInteger();
        LlmProvider scripted = (req, sig, onEvent) -> {
            if (step.incrementAndGet() == 1) {
                return new ChatResponse(
                        new Message.AssistantMessage(
                                List.of(new ContentBlock.ToolCallBlock("tc-1", "ping_tool", "{\"target\":\"db\"}")),
                                StopReason.TOOL_USE, TokenUsage.ZERO, Map.of()),
                        StopReason.TOOL_USE,
                        new TokenUsage(50, 10, 0, 0),
                        "gpt-4.1"
                );
            }
            return new ChatResponse(
                    Message.AssistantMessage.text("Pong complete."),
                    StopReason.END_TURN,
                    new TokenUsage(60, 12, 0, 0),
                    "gpt-4.1"
            );
        };

        contextRunner
                .withPropertyValues(
                        "openhusky.permissions.mode=ALLOW_ALL",
                        "openhusky.otel.agent-name=spring-otel-agent",
                        "openhusky.otel.capture-content=true"
                )
                .withBean(LlmProvider.class, () -> scripted)
                .withBean(OpenTelemetry.class, OTEL::getOpenTelemetry)
                .withUserConfiguration(PingToolsConfig.class)
                .run(context -> {
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    RunResult result = runtime.openSession("otel-s1", Principal.of("alice", "acme"))
                            .prompt("Ping db");
                    assertThat(result.finalText()).isEqualTo("Pong complete.");

                    List<SpanData> spans = OTEL.getSpans();
                    assertThat(spans)
                            .extracting(SpanData::getName)
                            .anyMatch(name -> name.startsWith("invoke_agent"))
                            .anyMatch(name -> name.startsWith("execute_tool"));
                });
    }

    @Test
    void multipleNamedAgentRuntimesBackOffCleanlyWithoutUniqueBeanConflict() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");
        LlmClient client = LlmClient.of(provider);
        ModelSpec model = ModelSpec.custom("gpt-4.1", 128_000, 8_192);
        AgentRuntime shopRuntime = AgentRuntime.builder().llmClient(client).model(model).systemPrompt("shop").build();
        AgentRuntime supportRuntime = AgentRuntime.builder().llmClient(client).model(model).systemPrompt("support").build();

        contextRunner
                .withBean("shopRuntime", AgentRuntime.class, () -> shopRuntime)
                .withBean("supportRuntime", AgentRuntime.class, () -> supportRuntime)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBeansOfType(AgentRuntime.class)).containsOnlyKeys("shopRuntime", "supportRuntime");
                    assertThat(context).doesNotHaveBean(AgUiRunner.class);
                });
    }

    @Test
    void worksWithoutOptionalDependenciesOnClasspath() {
        contextRunner
                .withClassLoader(new FilteredClassLoader(
                        AgUiRunner.class,
                        OpenHuskyOtel.class,
                        SqliteSessionStore.class
                ))
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.api-key=sk-test"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(AgentRuntime.class);
                    assertThat(context).doesNotHaveBean("openHuskyAgUiApprovalBroker");
                    assertThat(context).doesNotHaveBean("openHuskyOtelCustomizer");
                });
    }

    @Test
    void customContextStrategyAndContextPipelineBeansAutoWireIntoAgentRuntime() {
        ContextStrategy customStrategy = req -> new ContextPipeline.PreparedContext(
                req.projection().messages(), false, null, null, 0, 0, 0);
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.api-key=sk-test"
                )
                .withBean("customContextStrategy", ContextStrategy.class, () -> customStrategy)
                .run(context -> {
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.contextStrategy()).isSameAs(customStrategy);
                    assertThat(runtime.contextPipeline()).isNull();
                });

        ContextPipeline customPipeline = ContextPipeline.builder().protectedTailMessages(4).build();
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openai",
                        "openhusky.provider.api-key=sk-test"
                )
                .withBean("customContextPipeline", ContextPipeline.class, () -> customPipeline)
                .run(context -> {
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    assertThat(runtime.contextStrategy()).isSameAs(customPipeline);
                    assertThat(runtime.contextPipeline()).isSameAs(customPipeline);
                });
    }

    static class OrderTracker {
        final List<String> calls = new ArrayList<>();
    }

    @Configuration
    static class OrderedCustomizersConfig {

        @Bean
        @Order(1)
        AgentRuntimeCustomizer firstCustomizer(OrderTracker tracker) {
            return builder -> {
                tracker.calls.add("first");
                builder.systemPrompt("from-first");
            };
        }

        @Bean
        @Order(2)
        AgentRuntimeCustomizer secondCustomizer(OrderTracker tracker) {
            return builder -> {
                tracker.calls.add("second");
                builder.systemPrompt("from-second");
            };
        }
    }

    @Configuration
    static class PingToolsConfig {

        @Bean
        PingTools pingTools() {
            return new PingTools();
        }
    }

    @OpenHuskyTools
    static class PingTools {

        @Tool(description = "Ping a target", readOnly = true)
        public String pingTool(@ToolParam(description = "Target name") String target) {
            return "pong:" + target;
        }
    }

    @Test
    void gatewayPrefixedModelPreservesConfiguredWireIdWhileInheritingCatalogMetadata() {
        contextRunner
                .withPropertyValues(
                        "openhusky.provider.type=openrouter",
                        "openhusky.provider.api-key=sk-or-test",
                        "openhusky.provider.model=openai/gpt-4o"
                )
                .run(context -> {
                    ModelSpec spec = context.getBean(ModelSpec.class);
                    assertThat(spec.id()).isEqualTo("openai/gpt-4o");
                    assertThat(spec.contextWindow()).isEqualTo(128_000);
                    assertThat(spec.maxOutputTokens()).isEqualTo(16_384);
                    assertThat(spec.pricing().inputPerMillionUsd()).isEqualTo(2.50);
                });
    }
}
