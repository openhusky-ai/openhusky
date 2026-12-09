package dev.openhusky.spring;

import com.sun.net.httpserver.HttpServer;
import dev.openhusky.ai.gateway.FallbackProvider;
import dev.openhusky.ai.model.ChatResponse;
import dev.openhusky.ai.model.Message;
import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.ReasoningEffort;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.TokenUsage;
import dev.openhusky.ai.provider.LlmClient;
import dev.openhusky.ai.provider.LlmProvider;
import dev.openhusky.ai.transport.RequestAuth;
import dev.openhusky.core.runtime.AgentRuntime;
import dev.openhusky.core.runtime.AgentSession;
import dev.openhusky.core.runtime.ModelBindingResolver;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.session.SessionEntry;
import dev.openhusky.session.SessionStore;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class OpenHuskyModelRegistryTest {

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(OpenHuskyAutoConfiguration.class));

    @Test
    void multiModelRegistryWiresFallbackProviderPrimaryBeansAndModelBindingResolver() {
        LlmProvider primaryDown = (req, sig, onEvent) -> {
            throw new dev.openhusky.ai.error.RateLimitException("429", "anthropic", "", null, null);
        };
        LlmProvider secondaryUp = (req, sig, onEvent) -> new ChatResponse(
                Message.AssistantMessage.text("from-" + req.model().id()),
                StopReason.END_TURN,
                new TokenUsage(10, 5, 0, 0),
                req.model().id()
        );

        contextRunner
                .withBean("primaryProv", LlmProvider.class, () -> primaryDown)
                .withBean("backupProv", LlmProvider.class, () -> secondaryUp)
                .withPropertyValues(
                        "openhusky.default-model=smart",
                        "openhusky.providers.ark-cn.type=volcengine-ark",
                        "openhusky.providers.ark-cn.api-key=ark-test-key",
                        "openhusky.models.smart.provider=primaryProv",
                        "openhusky.models.smart.model=claude-sonnet-4-5",
                        "openhusky.models.smart.reasoning-effort=high",
                        "openhusky.models.smart.fallback.cooldown=30s",
                        "openhusky.models.smart.fallback.routes[0].provider=backupProv",
                        "openhusky.models.smart.fallback.routes[0].model=gpt-4.1",
                        "openhusky.models.fast.provider=backupProv",
                        "openhusky.models.fast.model=gpt-4.1-mini",
                        "openhusky.models.ark.provider=ark-cn",
                        "openhusky.models.ark.model=doubao-seed-1-6-250615"
                )
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    OpenHuskyModelRegistry registry = context.getBean(OpenHuskyModelRegistry.class);
                    assertThat(registry.defaultAlias()).isEqualTo("smart");
                    assertThat(registry.aliases()).containsExactlyInAnyOrder("smart", "fast", "ark");
                    assertThat(registry.require("smart").provider()).isInstanceOf(FallbackProvider.class);
                    assertThat(registry.require("ark").modelSpec().provider()).isEqualTo("volcengine-ark");

                    // Primary LlmClient & ModelSpec resolve unambiguously without multi-bean conflict
                    LlmClient primaryClient = context.getBean(LlmClient.class);
                    ModelSpec primarySpec = context.getBean(ModelSpec.class);
                    assertThat(primarySpec.id()).isEqualTo("claude-sonnet-4-5");
                    assertThat(primaryClient).isSameAs(registry.defaultModel().client());

                    // Fallback failover executes on primary 429
                    AgentRuntime runtime = context.getBean(AgentRuntime.class);
                    String reply = runtime.openSession("s-fb", Principal.anonymous())
                            .prompt("hello").finalText();
                    assertThat(reply).isEqualTo("from-gpt-4.1");

                    // ModelBindingResolver rehydrates persisted ModelChangeEntry across pods
                    SessionStore store = context.getBean(SessionStore.class);
                    store.appendToLeaf("s-switch", p -> new SessionEntry.ModelChangeEntry(
                            "mc-1", p, Instant.now(), "backupProv", "gpt-4.1-mini", "MEDIUM"));
                    AgentSession rehydrated = runtime.openSession("s-switch", Principal.anonymous());
                    assertThat(rehydrated.modelBinding().model().id()).isEqualTo("gpt-4.1-mini");
                    assertThat(rehydrated.modelBinding().reasoningEffort()).isEqualTo(ReasoningEffort.MEDIUM);

                    ModelBindingResolver resolver = context.getBean(ModelBindingResolver.class);
                    Optional<AgentSession.ModelBinding> dynamicOnRegisteredProvider =
                            resolver.resolve("ark-cn", "doubao-pro-32k", ReasoningEffort.LOW, Principal.anonymous());
                    assertThat(dynamicOnRegisteredProvider).isPresent();
                    assertThat(dynamicOnRegisteredProvider.get().model().provider()).isEqualTo("volcengine-ark");
                });
    }

    @Test
    void supportsRfc021CloudProvidersIncludingAzureLegacyV1ResponsesVertexExpressAndVertexAuthBean() throws Exception {
        List<String> observedPaths = new CopyOnWriteArrayList<>();
        AtomicReference<String> observedCustomHeader = new AtomicReference<>();
        AtomicReference<String> observedAuthHeader = new AtomicReference<>();

        HttpServer stub = HttpServer.create(new InetSocketAddress(0), 0);
        stub.createContext("/", exchange -> {
            observedPaths.add(exchange.getRequestURI().toString());
            String customHdr = exchange.getRequestHeaders().getFirst("X-Custom-Header");
            if (customHdr != null) {
                observedCustomHeader.set(customHdr);
            }
            String authHdr = exchange.getRequestHeaders().getFirst("Authorization");
            if (authHdr != null) {
                observedAuthHeader.set(authHdr);
            }
            String path = exchange.getRequestURI().toString();
            String sse;
            if (path.contains("publishers/google/models")) {
                sse = "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}]}\n\n";
            } else if (path.contains("/responses")) {
                sse = "event: response.output_text.delta\ndata: {\"type\":\"response.output_text.delta\",\"delta\":\"ok\"}\n\n"
                        + "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{\"id\":\"r1\",\"status\":\"completed\"}}\n\n";
            } else {
                sse = "data: {\"id\":\"r1\",\"choices\":[{\"delta\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":null}]}\n\n"
                        + "data: {\"id\":\"r1\",\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                        + "data: [DONE]\n\n";
            }
            byte[] body = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        stub.start();
        String baseUrl = "http://127.0.0.1:" + stub.getAddress().getPort();

        try {
            RequestAuth customVertexAuth = RequestAuth.bearer(() -> "gcp-adc-token");
            contextRunner
                    .withBean("gcpAdcAuth", RequestAuth.class, () -> customVertexAuth)
                    .withPropertyValues(
                            "openhusky.default-model=az-legacy",
                            "openhusky.providers.az-legacy.type=azure-openai",
                            "openhusky.providers.az-legacy.base-url=" + baseUrl,
                            "openhusky.providers.az-legacy.deployment=gpt4o-dep",
                            "openhusky.providers.az-legacy.api-version=2024-10-21",
                            "openhusky.providers.az-legacy.api-key=az-key",
                            "openhusky.providers.az-legacy.headers.X-Custom-Header=hello-azure",
                            "openhusky.providers.az-v1.type=azure-openai",
                            "openhusky.providers.az-v1.base-url=" + baseUrl,
                            "openhusky.providers.az-v1.api-key=az-key",
                            "openhusky.providers.az-resp.type=azure-openai-responses",
                            "openhusky.providers.az-resp.base-url=" + baseUrl,
                            "openhusky.providers.az-resp.api-key=az-key",
                            "openhusky.providers.vx-exp.type=vertex-ai-express",
                            "openhusky.providers.vx-exp.base-url=" + baseUrl,
                            "openhusky.providers.vx-exp.api-key=vx-key",
                            "openhusky.providers.vx-iam.type=vertex-ai",
                            "openhusky.providers.vx-iam.base-url=" + baseUrl,
                            "openhusky.providers.vx-iam.project=my-gcp-proj",
                            "openhusky.providers.vx-iam.location=us-central1",
                            "openhusky.providers.vx-iam.auth-bean=gcpAdcAuth",
                            "openhusky.models.az-legacy.provider=az-legacy",
                            "openhusky.models.az-legacy.model=gpt-4o",
                            "openhusky.models.az-v1.provider=az-v1",
                            "openhusky.models.az-v1.model=gpt-4.1",
                            "openhusky.models.az-resp.provider=az-resp",
                            "openhusky.models.az-resp.model=gpt-4.1",
                            "openhusky.models.vx-exp.provider=vx-exp",
                            "openhusky.models.vx-exp.model=gemini-2.5-flash",
                            "openhusky.models.vx-iam.provider=vx-iam",
                            "openhusky.models.vx-iam.model=gemini-2.5-pro"
                    )
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        OpenHuskyModelRegistry registry = context.getBean(OpenHuskyModelRegistry.class);
                        assertThat(registry.aliases()).containsExactlyInAnyOrder(
                                "az-legacy", "az-v1", "az-resp", "vx-exp", "vx-iam");

                        AgentRuntime runtime = context.getBean(AgentRuntime.class);
                        String text = runtime.openSession("s-az", Principal.anonymous())
                                .prompt("ping").finalText();
                        assertThat(text).isEqualTo("ok");
                        assertThat(observedPaths).contains("/openai/deployments/gpt4o-dep/chat/completions?api-version=2024-10-21");
                        assertThat(observedCustomHeader.get()).isEqualTo("hello-azure");

                        OpenHuskyModelRegistry.RegisteredModel vxIam = registry.require("vx-iam");
                        String vxReply = vxIam.client().complete(
                                dev.openhusky.ai.model.ChatRequest.builder(vxIam.modelSpec())
                                        .messages(List.of(Message.UserMessage.of("hi"))).build(),
                                dev.openhusky.ai.provider.AbortSignal.none()
                        ).message().plainText();
                        assertThat(vxReply).isEqualTo("ok");
                        assertThat(observedAuthHeader.get()).isEqualTo("Bearer gcp-adc-token");
                        assertThat(observedPaths).anyMatch(p -> p.contains("/v1/projects/my-gcp-proj/locations/us-central1/publishers/google/models/gemini-2.5-pro"));
                    });
        } finally {
            stub.stop(0);
        }
    }
}
