package dev.openhusky.core.runtime;

import dev.openhusky.ai.model.ModelSpec;
import dev.openhusky.ai.model.StopReason;
import dev.openhusky.ai.model.ToolSpec;
import dev.openhusky.ai.transport.Providers;
import dev.openhusky.core.context.ContextPipeline;
import dev.openhusky.core.policy.PermissionPolicy;
import dev.openhusky.core.tool.AgentTool;
import dev.openhusky.core.tool.Principal;
import dev.openhusky.core.tool.ToolContext;
import dev.openhusky.core.tool.ToolDiscoveryConfig;
import dev.openhusky.core.tool.ToolResult;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@Tag("live")
class ToolDiscoveryLiteLlmLiveTest {
    private static final String TARGET = "logistics_track_shipment";
    private static final String PACKAGE_ID = "PKG-7831";
    private static final String FOLLOW_UP_ID = "PKG-9027";

    @Test
    void progressive() {
        run(true);
    }

    @Test
    void full() {
        run(false);
    }

    private void run(boolean discovery) {
        String baseUrl = System.getenv("LITELLM_BASE_URL");
        String apiKey = System.getenv("LITELLM_API_KEY");
        String model = System.getenv("LITELLM_DISCOVERY_MODEL");
        Assumptions.assumeTrue(baseUrl != null && !baseUrl.isBlank() && apiKey != null && !apiKey.isBlank()
                && model != null && !model.isBlank(), "Set LiteLLM credentials and LITELLM_DISCOVERY_MODEL");
        int size = Integer.parseInt(System.getenv().getOrDefault("LITELLM_DISCOVERY_SIZE", "500"));
        assertTrue(size >= 15 && size <= 500);
        var tools = new ArrayList<>(ToolDiscoveryBenchmarkTest.build500ToolCorpus().subList(0, size));
        var receipts = Map.of(PACKAGE_ID, UUID.randomUUID().toString().substring(0, 8),
                FOLLOW_UP_ID, UUID.randomUUID().toString().substring(0, 8));
        var executions = new AtomicInteger();
        tools.replaceAll(tool -> TARGET.equals(tool.spec().name()) ? new AgentTool() {
            public ToolSpec spec() { return tool.spec(); }
            public boolean readOnly() { return true; }
            public ToolResult execute(ToolContext context, Map<String, Object> arguments) {
                executions.incrementAndGet();
                if (!(arguments.get("targetId") instanceof String id) || !receipts.containsKey(id)) {
                    return ToolResult.error("Unknown parcel");
                }
                return ToolResult.ok("Delivered. Receipt code " + receipts.get(id));
            }
        } : tool);

        var gateway = Providers.litellm(baseUrl, apiKey);
        var calls = new ArrayList<String>();
        var declarations = new ArrayList<List<String>>();
        String mode = discovery ? "progressive" : "full";
        var builder = AgentRuntime.builder()
                .model(new ModelSpec(model, "litellm", ModelSpec.Protocol.OPENAI_CHAT_COMPLETIONS,
                        128_000, 2048, new ModelSpec.Capabilities(true, false, false, true), ModelSpec.Pricing.ZERO))
                .provider((request, signal, onEvent) -> {
                    declarations.add(request.tools().stream().map(ToolSpec::name).toList());
                    long start = System.nanoTime();
                    var response = gateway.stream(request, signal, onEvent);
                    var names = response.message().toolCalls().stream().map(call -> call.name()).toList();
                    calls.addAll(names);
                    var usage = response.usage();
                    System.out.printf("RFC032 step mode=%s n=%d tools=%d input=%d cached=%d output=%d ms=%d calls=%s%n",
                            mode, declarations.size(), request.tools().size(), usage.totalInputTokens(), usage.cacheReadTokens(),
                            usage.outputTokens(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start), names);
                    return response;
                })
                .systemPrompt("Use the available tools to retrieve the requested data. Never guess a result.")
                .contextStrategy(ContextPipeline.none())
                .temperature(0.0).maxOutputTokens(2048).maxStepsPerTurn(5)
                .tools(tools).permissionPolicy(PermissionPolicy.readOnly());
        if (discovery) {
            builder.toolDiscovery(ToolDiscoveryConfig.builder().classifier(tool -> {
                String name = tool.spec().name();
                return ToolDiscoveryConfig.Exposure.deferred(name.substring(0, name.indexOf('_')));
            }).build());
        }
        try (var runtime = builder.build()) {
            var session = runtime.openSession(UUID.randomUUID().toString(), Principal.of("live-benchmark"));
            long start = System.nanoTime();
            var result = session.prompt(prompt(PACKAGE_ID));
            var usage = result.totalUsage();
            System.out.printf("RFC032 result mode=%s model=%s size=%d steps=%d input=%d cached=%d output=%d ms=%d executed=%d verified=%b%n",
                    mode, model, size, declarations.size(), usage.totalInputTokens(), usage.cacheReadTokens(),
                    usage.outputTokens(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start),
                    executions.get(), result.finalText().contains(receipts.get(PACKAGE_ID)));
            assertEquals(StopReason.END_TURN, result.stopReason());
            assertTrue(usage.totalInputTokens() > 0);
            if (discovery) {
                assertEquals(List.of("search_tools"), declarations.get(0));
                assertTrue(declarations.get(1).contains(TARGET));
            } else {
                assertEquals(size, declarations.get(0).size());
                assertTrue(declarations.get(0).contains(TARGET));
            }
            assertEquals(1, executions.get());
            assertTrue(result.finalText().contains(receipts.get(PACKAGE_ID)), "Model must return the random tool receipt");
            assertEquals(discovery ? List.of("search_tools", TARGET) : List.of(TARGET), calls);
            if (discovery) {
                calls.clear();
                declarations.clear();
                long nextStart = System.nanoTime();
                var next = session.prompt(prompt(FOLLOW_UP_ID));
                var nextUsage = next.totalUsage();
                System.out.printf("RFC032 reuse steps=%d input=%d cached=%d output=%d ms=%d verified=%b%n",
                        declarations.size(), nextUsage.totalInputTokens(), nextUsage.cacheReadTokens(), nextUsage.outputTokens(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - nextStart),
                        next.finalText().contains(receipts.get(FOLLOW_UP_ID)));
                assertTrue(declarations.get(0).contains(TARGET));
                assertEquals(List.of(TARGET), calls);
                assertEquals(2, executions.get());
                assertEquals(StopReason.END_TURN, next.stopReason());
                assertTrue(next.finalText().contains(receipts.get(FOLLOW_UP_ID)));
            }
        }
    }

    private static String prompt(String packageId) {
        return "请查一下包裹 " + packageId + " 的物流轨迹，最终只回复签收校验码。";
    }
}
