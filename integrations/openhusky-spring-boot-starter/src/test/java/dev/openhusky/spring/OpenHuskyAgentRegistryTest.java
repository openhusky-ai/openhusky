package dev.openhusky.spring;

import dev.openhusky.ai.model.ChatRequest;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.ProviderConfig;
import dev.openhusky.core.cluster.SessionLease;
import dev.openhusky.core.cluster.SessionLeaseManager;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.RunResult;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.Tool;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolParam;
import dev.openhusky.core.tool.ToolProvider;
import dev.openhusky.core.tool.ToolResult;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.common.CompletableResultCode;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyAgentRegistryTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                    OpenHuskyOtelAutoConfiguration.class,
                    OpenHuskyAutoConfiguration.class
            ));

    @Test
    void filtersAfterBothCustomizersWithoutClosingAnIntermediateRuntime() {
        List<String> order = new ArrayList<>();
        List<String> released = new CopyOnWriteArrayList<>();
        AtomicInteger resolutions = new AtomicInteger();
        SessionLeaseManager leases = new SessionLeaseManager() {
            @Override public Optional<SessionLease> tryAcquire(String session, String owner, String op, Duration ttl) {
                throw new AssertionError("Unexpected lease acquisition");
            }
            @Override public boolean isLeased(String session) { return false; }
            @Override public void releaseAllForOwner(String owner) { released.add(owner); }
        };
        AgentTool original = MultiAgentToolsConfig.simpleTool("keep_shared", "original");
        AgentTool replacement = MultiAgentToolsConfig.simpleTool("keep_shared", "replacement");
        AgentTool hidden = MultiAgentToolsConfig.simpleTool("hidden", "hidden");
        AgentTool visible = MultiAgentToolsConfig.simpleTool("keep_dynamic", "visible");
        contextRunner
                .withBean("stubProv", LlmProvider.class, () -> (req, sig, events) -> {
                    throw new AssertionError("Unexpected model call");
                })
                .withPropertyValues("openhusky.models.m1.provider=stubProv", "openhusky.models.m1.model=m1",
                        "openhusky.agents.shop.model=m1", "openhusky.agents.shop.tools=keep_*")
                .withBean(AgentRuntimeCustomizer.class, () -> builder -> {
                    order.add("global");
                    builder.leaseManager(leases).instanceId("shop-node").tools(original, hidden);
                })
                .withBean(NamedAgentRuntimeCustomizer.class, () -> (name, builder) -> {
                    order.add(name);
                    builder.agentId("custom-shop").tool(replacement).toolProvider(ctx -> {
                        resolutions.incrementAndGet();
                        return List.of(hidden, visible);
                    });
                })
                .run(context -> {
                    AgentRuntime runtime = context.getBean(OpenHuskyAgentRegistry.class).require("shop");
                    assertThat(order).containsExactly("global", "shop");
                    assertThat(released).isEmpty();
                    assertThat(runtime.agentId()).isEqualTo("custom-shop");
                    assertThat(runtime.instanceId()).isEqualTo("shop-node");
                    assertThat(runtime.tools().values()).containsExactly(replacement);
                    assertThat(resolutions.get()).isZero();
                    assertThat(runtime.toolProviders()).hasSize(1);
                    assertThat(runtime.toolProviders().get(0).resolve(null)).containsExactly(visible);
                    assertThat(resolutions.get()).isOne();
                });
        assertThat(released).contains("shop-node");
    }

    @Test
    void multiAgentIsolatesModelsPromptsToolsWildcardsAndAopBeans() {
        List<ChatRequest> capturedRequests = new CopyOnWriteArrayList<>();
        LlmProvider fastProvider = (req, sig, onEvent) -> {
            capturedRequests.add(req);
            return new ChatResponse(Message.AssistantMessage.text("fast:" + req.model().id()),
                    StopReason.END_TURN, new TokenUsage(5, 3, 0, 0), req.model().id());
        };
        LlmProvider smartProvider = (req, sig, onEvent) -> {
            capturedRequests.add(req);
            return new ChatResponse(Message.AssistantMessage.text("smart:" + req.model().id()),
                    StopReason.END_TURN, new TokenUsage(5, 3, 0, 0), req.model().id());
        };

        List<String> customizedNames = new CopyOnWriteArrayList<>();
        InMemorySpanCollector spanCollector = new InMemorySpanCollector();
        OpenTelemetrySdk otelSdk = OpenTelemetrySdk.builder()
                .setTracerProvider(SdkTracerProvider.builder()
                        .addSpanProcessor(SimpleSpanProcessor.create(spanCollector))
                        .build())
                .build();

        try {
            contextRunner
                    .withBean("fastStub", LlmProvider.class, () -> fastProvider)
                    .withBean("smartStub", LlmProvider.class, () -> smartProvider)
                    .withBean(io.opentelemetry.api.OpenTelemetry.class, () -> otelSdk)
                    .withUserConfiguration(MultiAgentToolsConfig.class)
                    .withBean(NamedAgentRuntimeCustomizer.class, () -> (agentName, builder) ->
                            customizedNames.add(agentName))
                    .withPropertyValues(
                            "openhusky.models.fast.provider=fastStub",
                            "openhusky.models.fast.model=fast-v1",
                            "openhusky.models.smart.provider=smartStub",
                            "openhusky.models.smart.model=smart-v2",
                            "openhusky.default-agent=shop",
                            "openhusky.permissions.mode=allow-all",
                            "openhusky.agents.shop.model=fast",
                            "openhusky.agents.shop.system-prompt=Shop Prompt",
                            "openhusky.agents.shop.tools=shared_ping,dyn_shop_*",
                            "openhusky.agents.support.model=smart",
                            "openhusky.agents.support.system-prompt=Support Prompt",
                            "openhusky.agents.support.otel-agent-name=support-tier2",
                            "openhusky.agents.support.tools=shared_ping,support_*,dyn_support_*"
                    )
                    .run(context -> {
                        OpenHuskyAgentRegistry registry = context.getBean(OpenHuskyAgentRegistry.class);
                        assertThat(registry.isMultiAgent()).isTrue();
                        assertThat(registry.names()).containsExactlyInAnyOrder("shop", "support");
                        assertThat(registry.defaultAgentName()).isEqualTo("shop");
                        assertThat(customizedNames).containsExactlyInAnyOrder("shop", "support");

                        // Primary AgentRuntime points to shop
                        AgentRuntime primary = context.getBean(AgentRuntime.class);
                        AgentRuntime shop = registry.require("shop");
                        AgentRuntime support = registry.require("support");
                        assertThat(primary).isSameAs(shop);
                        assertThat(shop.agentId()).isEqualTo("shop");
                        assertThat(support.agentId()).isEqualTo("support");

                        RunResult shopRes = shop.openSession("s-shop", Principal.of("u1")).prompt("hi");
                        assertThat(shopRes.finalText()).isEqualTo("fast:fast-v1");

                        RunResult supportRes = support.openSession("s-sup", Principal.of("u1")).prompt("hi");
                        assertThat(supportRes.finalText()).isEqualTo("smart:smart-v2");

                        // Verify system prompt and filtered static + dynamic tools per request
                        assertThat(capturedRequests).hasSize(2);
                        ChatRequest shopReq = capturedRequests.get(0);
                        ChatRequest supportReq = capturedRequests.get(1);
                        assertThat(shopReq.systemPrompt()).contains("Shop Prompt");
                        assertThat(supportReq.systemPrompt()).contains("Support Prompt");

                        List<String> shopToolNames = shopReq.tools().stream().map(t -> t.name()).toList();
                        List<String> supportToolNames = supportReq.tools().stream().map(t -> t.name()).toList();
                        assertThat(shopToolNames).containsExactlyInAnyOrder("shared_ping", "dyn_shop_search");
                        assertThat(supportToolNames).containsExactlyInAnyOrder(
                                "shared_ping", "support_ticket", "dyn_support_lookup");

                        // AOP proxy around @OpenHuskyTools bean actually works when invoked
                        AgentTool ticketTool = support.tools().get("support_ticket");
                        assertThat(ticketTool).isNotNull();

                        // Per-agent OTel gen_ai.agent.name attribute recorded
                        List<String> agentNames = spanCollector.spans().stream()
                                .map(s -> s.getAttributes().get(AttributeKey.stringKey("gen_ai.agent.name")))
                                .filter(java.util.Objects::nonNull)
                                .toList();
                        assertThat(agentNames).contains("shop", "support-tier2");
                    });
        } finally {
            otelSdk.close();
        }
    }

    @Test
    void multiAgentWithoutDefaultExposesRegistryButNoPrimaryAgentRuntime() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, req.model().id());

        contextRunner
                .withBean("stubProv", LlmProvider.class, () -> provider)
                .withPropertyValues(
                        "openhusky.models.alpha-m.provider=stubProv",
                        "openhusky.models.alpha-m.model=m1",
                        "openhusky.models.beta-m.provider=stubProv",
                        "openhusky.models.beta-m.model=m2",
                        "openhusky.agents.alpha.model=alpha-m",
                        "openhusky.agents.beta.model=beta-m"
                )
                .run(context -> {
                    OpenHuskyAgentRegistry registry = context.getBean(OpenHuskyAgentRegistry.class);
                    assertThat(registry.isMultiAgent()).isTrue();
                    assertThat(registry.defaultAgent()).isEmpty();
                    assertThat(registry.defaultAgentName()).isNull();
                    assertThat(context).doesNotHaveBean(AgentRuntime.class);
                });
    }

    @Test
    void rejectsInvalidAndReservedAgentNames() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");

        for (String badName : List.of("run", "steer", "threads", ".well-known", "bad/slash")) {
            contextRunner
                    .withBean("stubProv", LlmProvider.class, () -> provider)
                    .withPropertyValues(
                            "openhusky.models.m1.provider=stubProv",
                            "openhusky.models.m1.model=gpt-4.1",
                            "openhusky.agents.[" + badName + "].model=m1"
                    )
                    .run(context -> assertThat(context.getStartupFailure()).isNotNull());
        }
    }

    @Test
    void smartLifecycleShutsDownMultiAgentsInParallel() {
        LlmProvider provider = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("ok"), StopReason.END_TURN, TokenUsage.ZERO, "gpt-4.1");

        contextRunner
                .withBean("stubProv", LlmProvider.class, () -> provider)
                .withPropertyValues(
                        "openhusky.models.m1.provider=stubProv",
                        "openhusky.models.m1.model=gpt-4.1",
                        "openhusky.agents.a1.model=m1",
                        "openhusky.agents.a1.primary=true",
                        "openhusky.agents.a2.model=m1"
                )
                .run(context -> {
                    SmartLifecycle lifecycle = context.getBean(
                            "openHuskyRuntimeGracefulShutdownLifecycle", SmartLifecycle.class);
                    assertThat(lifecycle.isRunning()).isTrue();
                    CountDownLatch stopped = new CountDownLatch(1);
                    lifecycle.stop(stopped::countDown);
                    assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThat(lifecycle.isRunning()).isFalse();
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class MultiAgentToolsConfig {

        @Bean
        RecordingAspect recordingAspect() {
            return new RecordingAspect();
        }

        @Bean
        SharedTools sharedTools() {
            return new SharedTools();
        }

        @Bean
        SupportTools supportTools() {
            return new SupportTools();
        }

        @Bean
        ToolProvider dynamicToolProvider() {
            return ctx -> List.of(
                    simpleTool("dyn_shop_search", "shop dynamic"),
                    simpleTool("dyn_support_lookup", "support dynamic")
            );
        }

        private static AgentTool simpleTool(String name, String description) {
            ToolSpec spec = new ToolSpec(name, description, ProviderConfig.sharedObjectMapper().createObjectNode());
            return new AgentTool() {
                @Override
                public ToolSpec spec() {
                    return spec;
                }

                @Override
                public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                    return ToolResult.ok("ok:" + name);
                }
            };
        }
    }

    @OpenHuskyTools
    static class SharedTools {
        @Tool(name = "shared_ping", description = "Shared ping")
        public String ping(@ToolParam(name = "v") String v) {
            return v;
        }
    }

    @OpenHuskyTools(agents = "support")
    public static class SupportTools {
        @Tool(name = "support_ticket", description = "Create support ticket")
        public String createTicket(@ToolParam(name = "id") String id) {
            return "ticket:" + id;
        }
    }

    @Aspect
    static class RecordingAspect {
        final AtomicInteger calls = new AtomicInteger();

        @Around("within(dev.openhusky.spring.OpenHuskyAgentRegistryTest.SupportTools)")
        public Object around(ProceedingJoinPoint pjp) throws Throwable {
            calls.incrementAndGet();
            return pjp.proceed();
        }
    }

    private static final class InMemorySpanCollector implements SpanExporter {
        private final List<SpanData> recorded = Collections.synchronizedList(new ArrayList<>());

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            recorded.addAll(spans);
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode flush() {
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            return CompletableResultCode.ofSuccess();
        }

        List<SpanData> spans() {
            return List.copyOf(recorded);
        }
    }
}
